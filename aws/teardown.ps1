# PowerShell version of teardown.sh.
# Deletes everything created in the README exercises, including the Lambda health checker.
# Safe to re-run: errors for resources that are already gone are ignored.
#
# Run from the project folder:  .\aws\teardown.ps1
# If PowerShell blocks scripts:  powershell -ExecutionPolicy Bypass -File .\aws\teardown.ps1

$REGION = if ($env:REGION) { $env:REGION } else { "eu-north-1" }
$env:AWS_DEFAULT_REGION = $REGION
$ACCOUNT_ID = aws sts get-caller-identity --query Account --output text

Write-Host "== ECS"
aws ecs update-service --cluster payment-sim --service payment-sim --desired-count 0 2>$null | Out-Null
aws ecs delete-service --cluster payment-sim --service payment-sim --force 2>$null | Out-Null
aws ecs delete-cluster --cluster payment-sim 2>$null | Out-Null

Write-Host "== Lambda health checker + schedule (stop the schedule first, then the function)"
aws events remove-targets --rule payment-sim-health-every-minute --ids 1 2>$null | Out-Null
aws events delete-rule --name payment-sim-health-every-minute 2>$null | Out-Null
aws lambda delete-function --function-name payment-sim-health-checker 2>$null | Out-Null

Write-Host "== CloudWatch / SNS"
aws cloudwatch delete-alarms --alarm-names payment-sim-incident 2>$null | Out-Null
aws cloudwatch delete-alarms --alarm-names payment-sim-declines payment-sim-declines-acq-b payment-sim-success-rate-acq-a payment-sim-success-rate-acq-b payment-sim-success-rate-acq-c payment-sim-acquirer-failures-acq-a payment-sim-acquirer-failures-acq-b payment-sim-acquirer-failures-acq-c payment-sim-health-failing 2>$null | Out-Null
aws cloudwatch delete-dashboards --dashboard-names payment-sim 2>$null | Out-Null
aws logs delete-log-group --log-group-name /ecs/payment-sim 2>$null | Out-Null
aws logs delete-log-group --log-group-name /aws/lambda/payment-sim-health-checker 2>$null | Out-Null
aws sns delete-topic --topic-arn "arn:aws:sns:${REGION}:${ACCOUNT_ID}:payment-sim-alerts" 2>$null | Out-Null

Write-Host "== Secret + image repository"
aws secretsmanager delete-secret --secret-id payment-sim/acquirer-api-key --force-delete-without-recovery 2>$null | Out-Null
aws ecr delete-repository --repository-name payment-sim --force 2>$null | Out-Null

Write-Host "== IAM"
aws iam delete-role-policy --role-name paymentSimExecutionRole --policy-name read-acquirer-secret 2>$null | Out-Null
aws iam detach-role-policy --role-name paymentSimExecutionRole --policy-arn arn:aws:iam::aws:policy/service-role/AmazonECSTaskExecutionRolePolicy 2>$null | Out-Null
aws iam delete-role --role-name paymentSimExecutionRole 2>$null | Out-Null
aws iam detach-role-policy --role-name payment-sim-health-checker-role --policy-arn arn:aws:iam::aws:policy/service-role/AWSLambdaBasicExecutionRole 2>$null | Out-Null
aws iam delete-role --role-name payment-sim-health-checker-role 2>$null | Out-Null

Write-Host "== Security group (waits for the Fargate network interface to disappear)"
Start-Sleep -Seconds 60
$SG_ID = aws ec2 describe-security-groups --filters "Name=group-name,Values=payment-sim-sg" --query "SecurityGroups[0].GroupId" --output text 2>$null
if ($SG_ID -and $SG_ID -ne "None") {
    aws ec2 delete-security-group --group-id $SG_ID
    if ($LASTEXITCODE -ne 0) { Write-Host "Security group still in use - re-run this script in a few minutes." }
}

Write-Host "Done. Check the Billing console tomorrow to confirm costs stay at zero."
