# Upgrade: validation, richer payload, per-acquirer failures

This upgrade changes the app and the way you call it. It supersedes the payload examples in
README.md (the old three-field body now returns 400). All commands here are for Windows PowerShell.

## What changed

| Area | Before | Now |
|---|---|---|
| Request body | `amountCents`, `currency`, `acquirer` | adds `debtor` and `creditor` (`name`, `iban`), optional `reference`, optional `valueDate` |
| Validation | `if` statements in the controller | Bean Validation annotations on `PaymentRequest` and `Party`; errors handled in `ApiExceptionHandler` |
| Error response | one message | HTTP 400 with `{"error": "validation failed", "fields": {"debtor.iban": "..."}}` |
| Failure switch | one global rate | `?acquirer=acq-b` sets the rate for one acquirer; without it, all acquirers |
| Logs | outcome, acquirer, latency | adds `currency`, `amountCents`, `creditorCountry`; rejected requests log `outcome=REJECTED` |
| Stats | totals | adds `byAcquirer` and the injected failure rates |

Names and full IBANs are not written to the logs (personal data). `creditorCountry` is the first two
letters of the creditor IBAN. The IBAN check is a format check only, not a checksum check.

REJECTED is a different outcome from DECLINED: a rejected request never reached the acquirer, so it does
not trigger the declined-payments alarm.

## 1. Test locally first

In IntelliJ: right-click `src/test/java` > Run All Tests. Then run `PaymentSimApplication`.
If something does not compile, paste the error and I will fix it.

## 2. A helper to send payments (PowerShell)

Paste this once per PowerShell window. Set `$BASE` to `http://localhost:8080` for the local app, or to
your AWS address once it is deployed.

```powershell
$BASE = "http://localhost:8080"   # later: "http://${PUBLIC_IP}:8080"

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

Send-Payment
```

See the validation at work. This request has a bad IBAN and a negative amount:

```powershell
try { Send-Payment "acq-a" "123" -5 } catch { $_.ErrorDetails.Message }
```

You should see a 400 body listing `amountCents` and `creditor.iban`.

## 3. Redeploy to AWS

Docker Desktop must be running and `$ACCOUNT_ID` and `$REGION` set in the window.

```powershell
docker build -t payment-sim .
docker tag payment-sim:latest "$ACCOUNT_ID.dkr.ecr.$REGION.amazonaws.com/payment-sim:latest"
docker push "$ACCOUNT_ID.dkr.ecr.$REGION.amazonaws.com/payment-sim:latest"
aws ecs update-service --cluster payment-sim --service payment-sim --force-new-deployment
```

If the push fails with a login error, log in again (the `aws ecr get-login-password | docker login ...` line;
tokens last 12 hours).

The new task gets a **new public IP**. Wait about a minute until `running` is 1, then:

```powershell
aws ecs describe-services --cluster payment-sim --services payment-sim --query "services[0].{running:runningCount,pending:pendingCount,lastEvent:events[0].message}"

$TASK_ARN = aws ecs list-tasks --cluster payment-sim --service-name payment-sim --query "taskArns[0]" --output text
$ENI = aws ecs describe-tasks --cluster payment-sim --tasks $TASK_ARN --query "tasks[0].attachments[0].details[?name=='networkInterfaceId'].value" --output text
$PUBLIC_IP = aws ec2 describe-network-interfaces --network-interface-ids $ENI --query "NetworkInterfaces[0].Association.PublicIp" --output text
$BASE = "http://${PUBLIC_IP}:8080"
Invoke-RestMethod "$BASE/actuator/health"
```

During a rollout ECS briefly runs old and new tasks together; take the task that is RUNNING with the
newest start time if `list-tasks` returns two.

## 4. The per-acquirer drill

Goal: one acquirer fails while the others are fine, and you find it using only the logs.

1. Send a baseline to three acquirers:

```powershell
1..10 | ForEach-Object { "acq-a","acq-b","acq-c" | ForEach-Object { Send-Payment $_ | Out-Null } }
```

2. Break only one. Pick the acquirer yourself, or have someone else pick it so you do not know:

```powershell
Invoke-RestMethod -Method Post "$BASE/chaos/failure-rate?rate=0.8&acquirer=acq-b"
```

3. Keep sending traffic, with a few creditor countries mixed in:

```powershell
1..20 | ForEach-Object {
  "acq-a","acq-b","acq-c" | ForEach-Object { Send-Payment $_ | Out-Null }
  Send-Payment "acq-b" "DE89370400440532013000" | Out-Null
}
```

4. In CloudWatch > Logs > Log Analytics (same steps as before, log group `/ecs/payment-sim`):

```
SOURCE "/ecs/payment-sim" START=-1h END=0s
| filter ispresent(outcome)
| stats count(*) as total, sum(outcome = "DECLINED") as declined by acquirer
```

If `sum(...)` is not accepted in your console, use this instead:

```
SOURCE "/ecs/payment-sim" START=-1h END=0s
| filter outcome = "DECLINED"
| stats count(*) by acquirer
```

More queries to try:

```
| stats count(*) by outcome, bin(1m)
| filter outcome = "DECLINED" | stats count(*) by acquirer, creditorCountry
| filter outcome = "REJECTED" | stats count(*) by invalidFields
| stats pct(latencyMs, 95) by acquirer
```

(Each query starts with the `SOURCE ...` line from above.)

5. Check the app's own view: `Invoke-RestMethod "$BASE/payments/stats"` (look at `byAcquirer`).

6. Fix it. Without `acquirer` the call clears everything:

```powershell
Invoke-RestMethod -Method Post "$BASE/chaos/failure-rate?rate=0"
```

7. Write the post-mortem: timeline, impact, which acquirer and what share of its payments failed, how
you detected it (alarm and query), follow-up (for example, one alarm per acquirer).

Note: the existing alarm counts declines across all acquirers (threshold 5 per minute), so one failing
acquirer still triggers it if enough payments go to it. A good follow-up exercise is a metric filter with
the acquirer as a dimension, or a separate alarm per acquirer.

## 5. Interview talking points

- Request mapping: Jackson maps JSON to the record; constraints are annotations; one exception handler
  produces consistent 400 responses.
- Observability: structured logs, fields chosen for analysis (acquirer, country), personal data kept out
  of logs.
- Operations: per-acquirer failure isolation, how you found the failing acquirer, how a new version is
  rolled out (build, push, force a new deployment) and rolled back (previous image).
