# payment-sim: practise operating Java on AWS

> **Updated:** the app now needs a richer request body and has a per-acquirer failure switch. See `UPGRADE.md` (PowerShell commands). Payload examples below use the old 3-field format and will return 400 on the upgraded app.

A small Spring Boot "payments" service plus a step-by-step guide. It mirrors the stack in the
Senior IT Developer posting (Spring Boot on ECS, Lambda, CloudWatch, IAM, Secrets Manager),
so each exercise gives you something concrete to talk about in the interview.

The point is **operating** AWS, not just deploying to it: logs, alarms, least-privilege IAM,
secrets, and cost awareness.

> The code was written without being able to compile it (no internet in the authoring
> environment). Run `mvn test` first. If something does not compile, fix it locally; it is a
> small codebase and a good warm-up for debugging.

## What is in here

| Part | What it does |
|---|---|
| `src/main` | REST service: `POST /payments`, `GET /payments/{id}`, `GET /payments/stats`, `POST /chaos/failure-rate?rate=0.5` |
| Structured logs | One JSON line per payment (`outcome`, `acquirer`, `latencyMs`), ready for CloudWatch Logs Insights |
| Metrics | Micrometer counter `payments.processed` (visible at `/actuator/metrics`) |
| Secret handling | `ACQUIRER_API_KEY` is read from the environment. On ECS it is injected from Secrets Manager |
| `Dockerfile` | Multi-stage build, Java 17 |
| `aws/` | Task definition and IAM policy templates, plus `teardown.sh` |
| `lambda-health-checker/` | Java Lambda that checks `/actuator/health` on a schedule and fails when the app is unhealthy |

## Rules to keep costs near zero

1. Use a **non-root IAM user** or SSO login, not the root account.
2. Do **Exercise 0 (budget alarm)** before anything else.
3. Run `aws/teardown.sh` at the end of every session. Fargate bills while a task runs.
4. Everything here uses the smallest Fargate size, no load balancer, no database, no NAT gateway
   (those are the usual surprise costs). Check current prices on the AWS pricing pages.

## Exercise 0: Account safety and budget

1. In the console, open Billing > Budgets and create a **monthly cost budget of 5 EUR/USD** with an email alert at 80%.
2. Install the AWS CLI v2 and run `aws configure` (or `aws configure sso`). Pick a region; the
   commands below use `eu-north-1`.
3. Set shell variables:

```bash
export REGION=eu-north-1
export AWS_DEFAULT_REGION=$REGION
export ACCOUNT_ID=$(aws sts get-caller-identity --query Account --output text)
```

## Exercise 1: Run it locally

```bash
mvn test
mvn spring-boot:run
```

```bash
curl -s -X POST localhost:8080/payments -H 'Content-Type: application/json' \
  -d '{"amountCents":1999,"currency":"EUR","acquirer":"acq-a"}'
curl -s localhost:8080/payments/stats
curl -s localhost:8080/actuator/health
```

Look at the log line in the console. Note the JSON field names (`outcome`, `acquirer`, `latencyMs`);
the CloudWatch metric filter in Exercise 6 depends on them. If your log lines name them
differently, change the filter pattern to match.

## Exercise 2: Container image in ECR

```bash
aws ecr create-repository --repository-name payment-sim
aws ecr get-login-password | docker login --username AWS --password-stdin \
  $ACCOUNT_ID.dkr.ecr.$REGION.amazonaws.com

# On an Apple-silicon Mac keep --platform linux/amd64 (Fargate default is x86_64)
docker build --platform linux/amd64 -t payment-sim .
docker tag payment-sim:latest $ACCOUNT_ID.dkr.ecr.$REGION.amazonaws.com/payment-sim:latest
docker push $ACCOUNT_ID.dkr.ecr.$REGION.amazonaws.com/payment-sim:latest
```

## Exercise 3: Secrets Manager

```bash
SECRET_ARN=$(aws secretsmanager create-secret \
  --name payment-sim/acquirer-api-key \
  --secret-string "demo-key-123" \
  --query ARN --output text)
echo $SECRET_ARN
```

Talking point: the key never appears in the image, the task definition values, or Git.

## Exercise 4: IAM with least privilege

The ECS *execution role* is what lets ECS pull the image, write logs and fetch the secret.
Give it exactly that, and read access to **one** secret only.

```bash
aws iam create-role --role-name paymentSimExecutionRole \
  --assume-role-policy-document file://aws/trust-ecs-tasks.json

aws iam attach-role-policy --role-name paymentSimExecutionRole \
  --policy-arn arn:aws:iam::aws:policy/service-role/AmazonECSTaskExecutionRolePolicy

sed "s|SECRET_ARN|$SECRET_ARN|" aws/secret-read-policy.json > aws/secret-read-policy.rendered.json
aws iam put-role-policy --role-name paymentSimExecutionRole \
  --policy-name read-acquirer-secret \
  --policy-document file://aws/secret-read-policy.rendered.json
```

Experiment: temporarily remove the inline policy, redeploy, and read the ECS error
(`ResourceInitializationError ... AccessDeniedException`). Being able to diagnose that quickly
is exactly what "operating AWS" means. Then put the policy back.

## Exercise 5: Run on ECS Fargate

```bash
aws logs create-log-group --log-group-name /ecs/payment-sim
aws logs put-retention-policy --log-group-name /ecs/payment-sim --retention-in-days 7

sed -e "s/ACCOUNT_ID/$ACCOUNT_ID/g" -e "s/REGION/$REGION/g" -e "s|SECRET_ARN|$SECRET_ARN|g" \
  aws/taskdef.json > aws/taskdef.rendered.json

aws ecs create-cluster --cluster-name payment-sim
aws ecs register-task-definition --cli-input-json file://aws/taskdef.rendered.json

VPC_ID=$(aws ec2 describe-vpcs --filters Name=isDefault,Values=true --query 'Vpcs[0].VpcId' --output text)
SUBNETS=$(aws ec2 describe-subnets --filters Name=vpc-id,Values=$VPC_ID \
  --query 'Subnets[*].SubnetId' --output text | tr '\t' ',')
SG_ID=$(aws ec2 create-security-group --group-name payment-sim-sg \
  --description "payment-sim" --vpc-id $VPC_ID --query GroupId --output text)
MY_IP=$(curl -s https://checkip.amazonaws.com)
aws ec2 authorize-security-group-ingress --group-id $SG_ID --protocol tcp --port 8080 --cidr $MY_IP/32

aws ecs create-service --cluster payment-sim --service-name payment-sim \
  --task-definition payment-sim --desired-count 1 --launch-type FARGATE \
  --network-configuration "awsvpcConfiguration={subnets=[$SUBNETS],securityGroups=[$SG_ID],assignPublicIp=ENABLED}"
```

Find the public IP once the task is RUNNING (`aws ecs describe-services ...` or the console):

```bash
TASK_ARN=$(aws ecs list-tasks --cluster payment-sim --service-name payment-sim --query 'taskArns[0]' --output text)
ENI=$(aws ecs describe-tasks --cluster payment-sim --tasks $TASK_ARN \
  --query "tasks[0].attachments[0].details[?name=='networkInterfaceId'].value" --output text)
PUBLIC_IP=$(aws ec2 describe-network-interfaces --network-interface-ids $ENI \
  --query 'NetworkInterfaces[0].Association.PublicIp' --output text)
curl -s http://$PUBLIC_IP:8080/actuator/health
```

Then open CloudWatch > Log groups > `/ecs/payment-sim` and find your JSON log lines.

## Exercise 6: Observability (the core of this role)

Send some traffic, then use **Logs Insights** on `/ecs/payment-sim`:

```
fields @timestamp, outcome, acquirer, latencyMs
| filter outcome = "DECLINED"
| sort @timestamp desc
| limit 50
```

```
stats count(*) by outcome, bin(1m)
```

```
stats avg(latencyMs), pct(latencyMs, 95) by acquirer
```

Turn declines into a metric and an alarm with an email notification:

```bash
aws logs put-metric-filter --log-group-name /ecs/payment-sim \
  --filter-name declined-payments \
  --filter-pattern '{ $.outcome = "DECLINED" }' \
  --metric-transformations metricName=DeclinedPayments,metricNamespace=PaymentSim,metricValue=1,defaultValue=0

TOPIC_ARN=$(aws sns create-topic --name payment-sim-alerts --query TopicArn --output text)
aws sns subscribe --topic-arn $TOPIC_ARN --protocol email --notification-endpoint you@example.com
# confirm the subscription from your inbox

aws cloudwatch put-metric-alarm --alarm-name payment-sim-declines \
  --namespace PaymentSim --metric-name DeclinedPayments \
  --statistic Sum --period 60 --evaluation-periods 1 \
  --threshold 5 --comparison-operator GreaterThanOrEqualToThreshold \
  --treat-missing-data notBreaching --alarm-actions $TOPIC_ARN
```

**Incident drill** (do this several times, under a self-imposed time limit):

1. `curl -X POST "http://$PUBLIC_IP:8080/chaos/failure-rate?rate=0.6"`
2. Send 20 to 30 payments (a small `for` loop with `curl`).
3. Wait for the alarm email.
4. Using only Logs Insights, find: when it started, which acquirer, what the decline share is.
5. Fix it: `rate=0` and confirm the alarm returns to OK.
6. Write 5 lines of blameless post-mortem: timeline, impact, cause, detection, follow-up.

## Exercise 7: Lambda for operational tooling

```bash
# the app is reached from outside your IP, so open the port temporarily (toy app only!)
aws ec2 authorize-security-group-ingress --group-id $SG_ID --protocol tcp --port 8080 --cidr 0.0.0.0/0

cd lambda-health-checker && mvn -q package && cd ..

aws iam create-role --role-name healthCheckerRole \
  --assume-role-policy-document file://aws/trust-lambda.json
aws iam attach-role-policy --role-name healthCheckerRole \
  --policy-arn arn:aws:iam::aws:policy/service-role/AWSLambdaBasicExecutionRole
sleep 10   # let the role propagate

LAMBDA_ARN=$(aws lambda create-function --function-name payment-sim-health-checker \
  --runtime java17 --handler lv.practice.healthchecker.HealthChecker::handleRequest \
  --role arn:aws:iam::$ACCOUNT_ID:role/healthCheckerRole \
  --zip-file fileb://lambda-health-checker/target/health-checker.jar \
  --timeout 15 --memory-size 512 \
  --environment "Variables={APP_URL=http://$PUBLIC_IP:8080}" \
  --query FunctionArn --output text)

RULE_ARN=$(aws events put-rule --name payment-sim-health-schedule \
  --schedule-expression 'rate(5 minutes)' --query RuleArn --output text)
aws lambda add-permission --function-name payment-sim-health-checker \
  --statement-id events --action lambda:InvokeFunction \
  --principal events.amazonaws.com --source-arn $RULE_ARN
aws events put-targets --rule payment-sim-health-schedule --targets "Id=1,Arn=$LAMBDA_ARN"

aws cloudwatch put-metric-alarm --alarm-name health-checker-errors \
  --namespace AWS/Lambda --metric-name Errors \
  --dimensions Name=FunctionName,Value=payment-sim-health-checker \
  --statistic Sum --period 300 --evaluation-periods 1 \
  --threshold 1 --comparison-operator GreaterThanOrEqualToThreshold \
  --treat-missing-data notBreaching --alarm-actions $TOPIC_ARN
```

Test it by stopping the service (`--desired-count 0`) and waiting for the alarm.
Afterwards close the port again:
`aws ec2 revoke-security-group-ingress --group-id $SG_ID --protocol tcp --port 8080 --cidr 0.0.0.0/0`

Talking point: in a real setup this would sit behind a load balancer / private networking. The
task's public IP also changes on every redeploy, which is why production uses a stable endpoint.

Stretch: let the Lambda call `ecs:UpdateService` with `--force-new-deployment` when the check
fails (automated recovery). Give its role a policy scoped to that single service ARN.

## Exercise 8: Cost awareness

1. Open **Cost Explorer** and group by service. Find what ECS, CloudWatch and Secrets Manager cost.
2. Tag what you created (`project=payment-sim`) and enable the tag as a cost allocation tag.
3. Run `.\aws\teardown.ps1` (PowerShell), then check the next day that charges have stopped.

## Exercise 9: Database, Flyway and idempotency (local)

Payments are stored in a database through JPA (Hibernate). The schema is owned by **Flyway**:
`src/main/resources/db/migration/V1__create_payments.sql`. Never edit an applied migration; add
`V2__...sql` for the next change (Flyway checks a checksum and refuses to start if a file changed).

| Profile | Database | Use |
|---|---|---|
| default | in-memory H2 (MySQL mode) | tests, and ECS exactly as before (data is lost on restart) |
| `mysql` | real MySQL (Aurora MySQL is MySQL-compatible) | `docker compose up -d`, then run with the profile below |

```powershell
docker compose up -d
$env:SPRING_PROFILES_ACTIVE = "mysql"
mvn spring-boot:run
```

To look inside: `docker compose exec mysql mysql -upayments -ppayments payments -e "select id,status,acquirer,idempotency_key from payments; select version,description,success from flyway_schema_history;"`

**Idempotency.** `POST /payments` accepts an optional `Idempotency-Key` header. Repeating a request
with the same key returns the original payment and does not call the acquirer again; the same key with
a different request gives `422`. The unique constraint on `idempotency_key` also protects against two
identical requests arriving at once (`PaymentMysqlTest` proves it on a real MySQL via Testcontainers; it
needs Docker running and is skipped otherwise).

Known limit: when two identical requests really do arrive simultaneously, both may call the acquirer before
one of them loses the insert. The stricter pattern is *reserve first*: insert a `PENDING` row with the key,
call the acquirer, then update the row; a duplicate then finds the `PENDING` row and waits or gets `409`.
That needs a clean-up for rows stuck in `PENDING` after a crash. Good topic to discuss in an interview.

## Exercise 10: Resilient acquirer calls (retry, circuit breaker, failover)

`AcquirerRouter` sits between `PaymentService` and the fake acquirer:

1. **Retry** a technical error once on the same acquirer (short backoff).
2. **Circuit breaker** per acquirer (Resilience4j): after at least 5 calls with half of the last 10 failing, the
   circuit opens and that acquirer is skipped for 20 seconds, then 2 probe calls decide whether it closes again.
3. **Failover** to the next acquirer (`acquirer.routing.acquirers` in `application.yml`).

A **decline is not an error**: it is a valid answer, so it is final (no retry, no failover). Only a technical
error (`AcquirerUnavailableException`: timeout, connection error, 5xx) is retried and counted by the breaker.
The payment is stored under the acquirer that actually answered. If every acquirer fails, the payment is
declined with `reason=ACQUIRER_UNAVAILABLE`, attributed to the preferred acquirer.

Try it locally or on ECS (`$BASE` = the address of the app):

```powershell
Invoke-RestMethod -Method Post "$BASE/chaos/failure-rate?rate=1&acquirer=acq-b&type=error"   # acq-b is down
1..15 | ForEach-Object { Send-Payment "acq-b" | Select-Object status, acquirer }              # approved on acq-a
Invoke-RestMethod "$BASE/payments/stats"                                                      # circuitBreakers.acq-b = OPEN
Invoke-RestMethod -Method Post "$BASE/chaos/failure-rate?rate=0&acquirer=acq-b&type=error"   # acq-b is back
# wait 20 seconds, send a few more payments: the circuit goes HALF_OPEN and then CLOSED
```

Logs: every attempt writes a line with `attemptOutcome` (APPROVED, DECLINED, ERROR, CIRCUIT_OPEN); circuit changes write
`circuit breaker state change` with `circuitFrom` and `circuitTo`. The attempt field is NOT called `outcome`, because the
CloudWatch metric filters count `outcome` once per payment. CloudWatch: the `AcquirerFailures` metric and the
`payment-sim-acquirer-failures-<acquirer>` alarms tell operations an acquirer is failing while customers still get approvals.

Things to discuss: retries multiply load on a struggling acquirer (retry storm), so keep them few and rely on the breaker;
idempotency keys make retries safe; a breaker per acquirer, not one global; failing over a decline would be wrong.

## Cleanup

```powershell
.\aws\teardown.ps1
```

## How this maps to the job posting

| Posting asks for | Where you practised it |
|---|---|
| CloudWatch alarms | Exercises 6 and 7 |
| ECS / Lambda operations | Exercises 5 and 7 |
| IAM least-privilege | Exercise 4 |
| Secrets Manager | Exercise 3 |
| Cost awareness | Exercise 8, teardown script |
| Reading logs and metrics under time pressure | Exercise 6 incident drill |
| Incident response, blameless post-mortems | Exercise 6 steps 4 to 6 |
| Operational tooling, automated recovery | Exercise 7 and its stretch |
| Spring Boot services | the app itself |

## Ideas for later

- Put an Application Load Balancer in front and use private subnets.
- Add RDS MySQL with Flyway migrations (the posting mentions Aurora MySQL and Flyway). Use the smallest instance and delete it right after.
- Add distributed tracing (OpenTelemetry with X-Ray).
- Describe the infrastructure as code with CloudFormation or Terraform instead of CLI commands.
- Add ECS autoscaling and an alarm on CPU or memory.
