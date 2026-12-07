# Rebuilds everything the exercises need in AWS (Windows PowerShell).
#
# Run it DOT-SOURCED from the project folder, so the variables ($BASE, $PUBLIC_IP, $TOPIC_ARN ...)
# and the helper functions (Send-Payment, Update-AppIp) stay available in your window afterwards:
#
#   . .\aws\setup.ps1 -Email you@example.com
#   . .\aws\setup.ps1 -Email you@example.com -WithHealthChecker     # also deploys the Lambda health checker
#
# -WithHealthChecker needs lambda-health-checker\target\health-checker.jar (the script builds it
# if Maven is on your PATH; otherwise build it in IntelliJ: Maven > lambda-health-checker > clean, package).
# NOTE: a Lambda outside a VPC has no fixed IP, so -WithHealthChecker opens port 8080 to the whole
# internet (0.0.0.0/0). That is fine for a short practice session; teardown removes the security group.
#
# Before you start:
#   - Docker Desktop is running, and aws login is valid (aws sts get-caller-identity works).
#   - The local image exists (docker build -t payment-sim .), or this script builds it.
#   - If docker login fails with "The stub received bad data", your ~\.docker\config.json needs the
#     registry under "auths" (see the notes in the handoff).
# Afterwards confirm the email subscription: click "Confirm subscription" in the AWS email.
# After a redeploy the public IP changes: run  Update-AppIp  (it also repoints the Lambda).
# Undo everything with:  .\aws\teardown.ps1

param(
    [Parameter(Mandatory = $true)][string]$Email,
    [switch]$WithHealthChecker
)

$REGION = "eu-north-1"
$env:AWS_DEFAULT_REGION = $REGION
$ACCOUNT_ID = aws sts get-caller-identity --query Account --output text
if (-not $ACCOUNT_ID -or $ACCOUNT_ID -eq "None") { Write-Host "Not logged in to AWS. Run: aws login"; return }
$REGISTRY = "$ACCOUNT_ID.dkr.ecr.$REGION.amazonaws.com"

Write-Host "== 1. Image: build, ECR repository, push"
docker build -t payment-sim .
aws ecr create-repository --repository-name payment-sim | Out-Null
aws ecr get-login-password | docker login --username AWS --password-stdin $REGISTRY
docker tag payment-sim:latest "$REGISTRY/payment-sim:latest"
docker push "$REGISTRY/payment-sim:latest"

Write-Host "== 2. Secret"
$SECRET_ARN = aws secretsmanager create-secret --name payment-sim/acquirer-api-key --secret-string "demo-key-123" --query ARN --output text

Write-Host "== 3. IAM execution role (read access to this one secret only)"
aws iam create-role --role-name paymentSimExecutionRole --assume-role-policy-document file://aws/trust-ecs-tasks.json | Out-Null
aws iam attach-role-policy --role-name paymentSimExecutionRole --policy-arn arn:aws:iam::aws:policy/service-role/AmazonECSTaskExecutionRolePolicy
(Get-Content aws\secret-read-policy.json) -replace "SECRET_ARN", $SECRET_ARN | Set-Content -Encoding ascii aws\secret-read-policy.rendered.json
aws iam put-role-policy --role-name paymentSimExecutionRole --policy-name read-acquirer-secret --policy-document file://aws/secret-read-policy.rendered.json
Start-Sleep -Seconds 15

Write-Host "== 4. Log group, task definition, cluster"
aws logs create-log-group --log-group-name /ecs/payment-sim
aws logs put-retention-policy --log-group-name /ecs/payment-sim --retention-in-days 7
(Get-Content aws\taskdef.json) -creplace "ACCOUNT_ID", $ACCOUNT_ID -creplace "REGION", $REGION -creplace "SECRET_ARN", $SECRET_ARN | Set-Content -Encoding ascii aws\taskdef.rendered.json
aws ecs create-cluster --cluster-name payment-sim | Out-Null
aws ecs register-task-definition --cli-input-json file://aws/taskdef.rendered.json | Out-Null

Write-Host "== 5. Network (default VPC) and service"
$VPC_ID = aws ec2 describe-vpcs --filters Name=isDefault,Values=true --query "Vpcs[0].VpcId" --output text
$SUBNETS = (aws ec2 describe-subnets --filters "Name=vpc-id,Values=$VPC_ID" --query "Subnets[*].SubnetId" --output text) -replace "\s+", ","
$SG_ID = aws ec2 create-security-group --group-name payment-sim-sg --description "payment-sim" --vpc-id $VPC_ID --query GroupId --output text
if (-not $SG_ID -or $SG_ID -eq "None") {
    $SG_ID = aws ec2 describe-security-groups --filters "Name=group-name,Values=payment-sim-sg" --query "SecurityGroups[0].GroupId" --output text
}
$MY_IP = (Invoke-RestMethod https://checkip.amazonaws.com).Trim()
aws ec2 authorize-security-group-ingress --group-id $SG_ID --protocol tcp --port 8080 --cidr "$MY_IP/32" | Out-Null
aws ecs create-service --cluster payment-sim --service-name payment-sim --task-definition payment-sim --desired-count 1 --launch-type FARGATE --network-configuration "awsvpcConfiguration={subnets=[$SUBNETS],securityGroups=[$SG_ID],assignPublicIp=ENABLED}" | Out-Null

Write-Host "== 6. Alerting: metric filter, email topic, alarm (alerts on ALARM and on recovery)"
@'
{
  "logGroupName": "/ecs/payment-sim",
  "filterName": "declined-payments",
  "filterPattern": "{ $.outcome = \"DECLINED\" }",
  "metricTransformations": [
    { "metricName": "DeclinedPayments", "metricNamespace": "PaymentSim", "metricValue": "1", "defaultValue": 0 }
  ]
}
'@ | Set-Content -Encoding ascii aws\metric-filter.json
aws logs put-metric-filter --cli-input-json file://aws/metric-filter.json
$TOPIC_ARN = aws sns create-topic --name payment-sim-alerts --query TopicArn --output text
aws sns subscribe --topic-arn $TOPIC_ARN --protocol email --notification-endpoint $Email | Out-Null
aws cloudwatch put-metric-alarm --alarm-name payment-sim-declines --namespace PaymentSim --metric-name DeclinedPayments --statistic Sum --period 60 --evaluation-periods 1 --threshold 5 --comparison-operator GreaterThanOrEqualToThreshold --treat-missing-data notBreaching --alarm-actions $TOPIC_ARN --ok-actions $TOPIC_ARN

Write-Host "== 6b. Per-acquirer metric (dimensions Acquirer + Outcome) and success-rate alarms"
@'
{
  "logGroupName": "/ecs/payment-sim",
  "filterName": "payment-outcomes",
  "filterPattern": "{ ($.outcome = \"APPROVED\") || ($.outcome = \"DECLINED\") }",
  "metricTransformations": [
    {
      "metricName": "PaymentOutcomes",
      "metricNamespace": "PaymentSim",
      "metricValue": "1",
      "dimensions": { "Acquirer": "$.acquirer", "Outcome": "$.outcome" }
    }
  ]
}
'@ | Set-Content -Encoding ascii aws\metric-filter-outcomes.json
aws logs put-metric-filter --cli-input-json file://aws/metric-filter-outcomes.json
# Success rate = 100 * approved / (approved + declined) per acquirer. FILL(x,0) treats a minute with
# no declines as 0 declines. Alarm: rate below 90% in 2 of the last 3 minutes. No traffic = no data = OK.
foreach ($a in "acq-a", "acq-b", "acq-c") {
@"
[
  {"Id":"ok","MetricStat":{"Metric":{"Namespace":"PaymentSim","MetricName":"PaymentOutcomes","Dimensions":[{"Name":"Acquirer","Value":"$a"},{"Name":"Outcome","Value":"APPROVED"}]},"Period":60,"Stat":"Sum"},"ReturnData":false},
  {"Id":"bad","MetricStat":{"Metric":{"Namespace":"PaymentSim","MetricName":"PaymentOutcomes","Dimensions":[{"Name":"Acquirer","Value":"$a"},{"Name":"Outcome","Value":"DECLINED"}]},"Period":60,"Stat":"Sum"},"ReturnData":false},
  {"Id":"rate","Expression":"100 * FILL(ok,0) / (FILL(ok,0) + FILL(bad,0))","Label":"$a success rate %","ReturnData":true}
]
"@ | Set-Content -Encoding ascii "aws\alarm-success-$a.json"
    aws cloudwatch put-metric-alarm --alarm-name "payment-sim-success-rate-$a" --metrics "file://aws/alarm-success-$a.json" --evaluation-periods 3 --datapoints-to-alarm 2 --threshold 90 --comparison-operator LessThanThreshold --treat-missing-data notBreaching --alarm-actions $TOPIC_ARN --ok-actions $TOPIC_ARN
}

Write-Host "== 6b2. Composite alarm: one notification per incident; the child alarms stop emailing"
@"
{
  "AlarmName": "payment-sim-incident",
  "AlarmDescription": "One notification when any payment alarm is in ALARM",
  "AlarmRule": "ALARM(\"payment-sim-success-rate-acq-a\") OR ALARM(\"payment-sim-success-rate-acq-b\") OR ALARM(\"payment-sim-success-rate-acq-c\") OR ALARM(\"payment-sim-declines\")",
  "ActionsEnabled": true,
  "AlarmActions": ["$TOPIC_ARN"],
  "OKActions": ["$TOPIC_ARN"]
}
"@ | Set-Content -Encoding ascii aws\composite-incident.json
aws cloudwatch put-composite-alarm --cli-input-json file://aws/composite-incident.json
aws cloudwatch disable-alarm-actions --alarm-names payment-sim-success-rate-acq-a payment-sim-success-rate-acq-b payment-sim-success-rate-acq-c payment-sim-declines

Write-Host "== 6d. Acquirer failures: metric per acquirer (from the router's attempt log lines) and an alarm each"
@'
{
  "logGroupName": "/ecs/payment-sim",
  "filterName": "acquirer-failures",
  "filterPattern": "{ ($.attemptOutcome = \"ERROR\") || ($.attemptOutcome = \"CIRCUIT_OPEN\") }",
  "metricTransformations": [
    {
      "metricName": "AcquirerFailures",
      "metricNamespace": "PaymentSim",
      "metricValue": "1",
      "dimensions": { "Acquirer": "$.acquirer" }
    }
  ]
}
'@ | Set-Content -Encoding ascii aws\metric-filter-failures.json
aws logs put-metric-filter --cli-input-json file://aws/metric-filter-failures.json
# Customers are not affected while failover works (payments are approved on another acquirer), so this
# alarm tells operations "acquirer X is failing / skipped", it does not mean payments are failing.
foreach ($a in "acq-a", "acq-b", "acq-c") {
    aws cloudwatch put-metric-alarm --alarm-name "payment-sim-acquirer-failures-$a" --namespace PaymentSim --metric-name AcquirerFailures --dimensions "Name=Acquirer,Value=$a" --statistic Sum --period 60 --evaluation-periods 1 --threshold 3 --comparison-operator GreaterThanOrEqualToThreshold --treat-missing-data notBreaching --alarm-actions $TOPIC_ARN --ok-actions $TOPIC_ARN
}

Write-Host "== 6c. CloudWatch dashboard (success rate per acquirer, p95 latency, health availability, alarm status)"
$acqs = "acq-a", "acq-b", "acq-c"
$rm = @(); $i = 0
foreach ($a in $acqs) {
    $i++
    $rm += '[{"expression":"100*FILL(ok' + $i + ',0)/(FILL(ok' + $i + ',0)+FILL(bad' + $i + ',0))","label":"' + $a + '","id":"r' + $i + '"}]'
    $rm += '["PaymentSim","PaymentOutcomes","Acquirer","' + $a + '","Outcome","APPROVED",{"id":"ok' + $i + '","visible":false}]'
    $rm += '["PaymentSim","PaymentOutcomes","Acquirer","' + $a + '","Outcome","DECLINED",{"id":"bad' + $i + '","visible":false}]'
}
$rateJson = $rm -join ","
$dash = @"
{ "widgets": [
  {"type":"alarm","x":0,"y":0,"width":24,"height":4,"properties":{"title":"Alarms","alarms":[
    "arn:aws:cloudwatch:${REGION}:${ACCOUNT_ID}:alarm:payment-sim-success-rate-acq-a",
    "arn:aws:cloudwatch:${REGION}:${ACCOUNT_ID}:alarm:payment-sim-success-rate-acq-b",
    "arn:aws:cloudwatch:${REGION}:${ACCOUNT_ID}:alarm:payment-sim-success-rate-acq-c",
    "arn:aws:cloudwatch:${REGION}:${ACCOUNT_ID}:alarm:payment-sim-declines",
    "arn:aws:cloudwatch:${REGION}:${ACCOUNT_ID}:alarm:payment-sim-health-failing"]}},
  {"type":"metric","x":0,"y":4,"width":12,"height":6,"properties":{"title":"Payment success rate % per acquirer (SLO 99%)","region":"${REGION}","view":"timeSeries","stat":"Sum","period":60,"yAxis":{"left":{"min":0,"max":100}},"annotations":{"horizontal":[{"label":"SLO","value":99}]},"metrics":[ $rateJson ]}},
  {"type":"log","x":12,"y":4,"width":12,"height":6,"properties":{"title":"p95 latency ms (SLO under 500)","region":"${REGION}","view":"timeSeries","query":"SOURCE '/ecs/payment-sim' | filter ispresent(latencyMs) | stats pct(latencyMs, 95) as p95 by bin(1m)"}},
  {"type":"metric","x":0,"y":10,"width":12,"height":6,"properties":{"title":"Health check availability % (SLO 99.9%)","region":"${REGION}","view":"timeSeries","stat":"Sum","period":60,"yAxis":{"left":{"min":0,"max":100}},"annotations":{"horizontal":[{"label":"SLO","value":99.9}]},"metrics":[[{"expression":"100*(m2-FILL(m1,0))/m2","label":"availability","id":"e1"}],["AWS/Lambda","Errors","FunctionName","payment-sim-health-checker",{"id":"m1","visible":false}],["AWS/Lambda","Invocations","FunctionName","payment-sim-health-checker",{"id":"m2","visible":false}]]}}
]}
"@
$dash | Set-Content -Encoding ascii aws\dashboard.json
aws cloudwatch put-dashboard --dashboard-name payment-sim --dashboard-body file://aws/dashboard.json | Out-Null

Write-Host "== 7. Waiting for the task to run (up to 5 minutes)"
for ($i = 0; $i -lt 30; $i++) {
    $running = aws ecs describe-services --cluster payment-sim --services payment-sim --query "services[0].runningCount" --output text
    if ($running -eq "1") { break }
    Start-Sleep -Seconds 10
}

$TASK_ARN = aws ecs list-tasks --cluster payment-sim --service-name payment-sim --query "taskArns[0]" --output text
$ENI = aws ecs describe-tasks --cluster payment-sim --tasks $TASK_ARN --query "tasks[0].attachments[0].details[?name=='networkInterfaceId'].value" --output text
$PUBLIC_IP = aws ec2 describe-network-interfaces --network-interface-ids $ENI --query "NetworkInterfaces[0].Association.PublicIp" --output text
$BASE = "http://${PUBLIC_IP}:8080"

function Send-Payment($acquirer = "acq-a", $iban = "NO9386011117947", $amount = 1999) {
    $body = @{
        amountCents = $amount
        currency    = "EUR"
        acquirer    = $acquirer
        debtor      = @{ name = "Anna Berzina";     iban = "LV80BANK0000435195001" }
        creditor    = @{ name = "Nordic Travel AS"; iban = $iban }
        reference   = "INV-1001"
    } | ConvertTo-Json -Depth 4
    Invoke-RestMethod -Method Post -Uri "$BASE/payments" -ContentType "application/json" -Body $body
}

# After a redeploy the task gets a new public IP. This looks it up again, updates $BASE and
# $PUBLIC_IP in your window, and repoints the Lambda health checker (if it exists).
function Update-AppIp {
    $old = $global:PUBLIC_IP
    $arns = aws ecs list-tasks --cluster payment-sim --service-name payment-sim --desired-status RUNNING --query "taskArns" --output text
    if (-not $arns -or $arns -eq "None") { Write-Host "No running task yet."; return }
    $arnList = $arns -split "\s+"
    $eni = aws ecs describe-tasks --cluster payment-sim --tasks $arnList --query "sort_by(tasks,&createdAt)[-1].attachments[0].details[?name=='networkInterfaceId'].value" --output text
    $global:PUBLIC_IP = aws ec2 describe-network-interfaces --network-interface-ids $eni --query "NetworkInterfaces[0].Association.PublicIp" --output text
    $global:BASE = "http://$($global:PUBLIC_IP):8080"
    if ($global:PUBLIC_IP -eq $old) { Write-Host "Address unchanged: $($global:PUBLIC_IP)" }
    else { Write-Host "Address changed: $old -> $($global:PUBLIC_IP)" }
    try { $h = Invoke-RestMethod "$($global:BASE)/actuator/health" -TimeoutSec 3; Write-Host "App answers: $($h.status)" }
    catch { Write-Host "App does not answer yet (still starting?)" }
    $envJson = '{"Variables":{"APP_URL":"' + $global:BASE + '"}}'
    $envJson | Set-Content -Encoding ascii aws\lambda-env.json
    aws lambda update-function-configuration --function-name payment-sim-health-checker --environment file://aws/lambda-env.json 2>$null | Out-Null
}

if ($WithHealthChecker) {
    Write-Host "== 8. Lambda health checker, 1-minute schedule and failure alarm"
    $JAR_PATH = "lambda-health-checker\target\health-checker.jar"
    if (-not (Test-Path $JAR_PATH) -and (Get-Command mvn -ErrorAction SilentlyContinue)) {
        Push-Location lambda-health-checker
        mvn -q clean package
        Pop-Location
    }
    if (-not (Test-Path $JAR_PATH)) {
        Write-Host "Skipping the Lambda: $JAR_PATH not found. Build it in IntelliJ (Maven > lambda-health-checker > clean, package), then re-run with -WithHealthChecker."
    }
    else {
        $JAR_FULL = (Resolve-Path $JAR_PATH).Path

        Write-Host "Opening port 8080 to the internet so the Lambda can reach the app (practice only)."
        aws ec2 authorize-security-group-ingress --group-id $SG_ID --protocol tcp --port 8080 --cidr 0.0.0.0/0 | Out-Null

        Write-Host "Waiting for the app to answer /actuator/health (up to 2 minutes)..."
        for ($i = 0; $i -lt 24; $i++) {
            try {
                $h = Invoke-RestMethod "$BASE/actuator/health" -TimeoutSec 5
                if ($h.status -eq "UP") { break }
            } catch { }
            Start-Sleep -Seconds 5
        }

        # Role: may only write its own logs (least privilege).
        $trust = '{"Version":"2012-10-17","Statement":[{"Effect":"Allow","Principal":{"Service":"lambda.amazonaws.com"},"Action":"sts:AssumeRole"}]}'
        $trust | Set-Content -Encoding ascii aws\trust-lambda.json
        aws iam create-role --role-name payment-sim-health-checker-role --assume-role-policy-document file://aws/trust-lambda.json | Out-Null
        aws iam attach-role-policy --role-name payment-sim-health-checker-role --policy-arn arn:aws:iam::aws:policy/service-role/AWSLambdaBasicExecutionRole
        $LAMBDA_ROLE_ARN = "arn:aws:iam::${ACCOUNT_ID}:role/payment-sim-health-checker-role"
        Start-Sleep -Seconds 15

        # Function: APP_URL is the base address; the code appends /actuator/health.
        $envJson = '{"Variables":{"APP_URL":"' + $BASE + '"}}'
        $envJson | Set-Content -Encoding ascii aws\lambda-env.json
        aws lambda create-function --function-name payment-sim-health-checker --runtime java17 --handler "lv.practice.healthchecker.HealthChecker::handleRequest" --role $LAMBDA_ROLE_ARN --zip-file "fileb://$JAR_FULL" --timeout 30 --memory-size 512 --environment file://aws/lambda-env.json | Out-Null

        # Schedule: EventBridge rule invokes the function every minute (use 5 minutes in real life).
        $FN_ARN = aws lambda get-function --function-name payment-sim-health-checker --query Configuration.FunctionArn --output text
        $RULE_ARN = aws events put-rule --name payment-sim-health-every-minute --schedule-expression "rate(1 minute)" --query RuleArn --output text
        aws lambda add-permission --function-name payment-sim-health-checker --statement-id events-invoke --action lambda:InvokeFunction --principal events.amazonaws.com --source-arn $RULE_ARN | Out-Null
        $targets = '[{"Id":"1","Arn":"' + $FN_ARN + '"}]'
        $targets | Set-Content -Encoding ascii aws\lambda-targets.json
        aws events put-targets --rule payment-sim-health-every-minute --targets file://aws/lambda-targets.json | Out-Null

        # Alarm: two failed checks in a row. Emails on ALARM and on recovery, same topic as the declines alarm.
        aws cloudwatch put-metric-alarm --alarm-name payment-sim-health-failing --namespace AWS/Lambda --metric-name Errors --dimensions Name=FunctionName,Value=payment-sim-health-checker --statistic Sum --period 60 --evaluation-periods 2 --threshold 1 --comparison-operator GreaterThanOrEqualToThreshold --treat-missing-data notBreaching --alarm-actions $TOPIC_ARN --ok-actions $TOPIC_ARN
        Write-Host "Health checker is running every minute."
    }
}

Write-Host ""
Write-Host "Address of the app: $BASE"
Write-Host "Check:  Invoke-RestMethod `"`$BASE/actuator/health`"   then   Send-Payment"
Write-Host "After a redeploy the IP changes: run  Update-AppIp"
Write-Host "Remember to confirm the AWS subscription email, and to run .\aws\teardown.ps1 when you are done."
