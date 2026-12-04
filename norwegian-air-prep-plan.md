# Norwegian Air Resources: Senior IT Developer, prep plan (technical interview 15 Dec 2026)

Source: https://www.cv.lv/lv/vacancy/1682268/norwegian-air-resources-latvia/senior-it-developer
Role: founding Payment Operations hub in Riga (runbooks, monitoring, on-call model). Interview: about 2 h on site, 1 h technical + 1 h discussion.

## Posting vs. where I am

| Requirement in the posting | Status |
|---|---|
| Java, Spring Boot, clean tested code | Strong (SEB). Revise Spring internals and testing Q&A |
| On-call, incident lead, blameless post-mortems | Strong on on-call (7 years). Write a post-mortem from the drills |
| CloudWatch alarms, Logs Insights | Done in payment-sim (declines alarm, health-failing alarm, OK emails, queries) |
| ECS and Lambda operations | Done (Fargate service, redeploys, Java Lambda health checker with schedule) |
| IAM least privilege, Secrets Manager | Done (execution role limited to one secret, Lambda role logs only) |
| Cost awareness | Partly: add an AWS Budgets alarm, talk through the Cost and Usage check |
| Payment success rate per acquirer/PSP | Next: per-acquirer metric (metric filter with dimension) and alarm |
| SLOs: availability, latency, success rate | Learn and write down SLIs/SLOs/error budget for payment-sim |
| Aurora MySQL, Flyway | Gap: Flyway + MySQL in local Docker; Aurora concepts (writer/reader endpoints, failover) |
| Distributed tracing, SumoLogic | Gap: Micrometer Tracing / OpenTelemetry trace IDs in logs; map SumoLogic to Logs Insights |
| 3DS/SCA, settlement, refunds, chargebacks, reconciliation, PCI | Gap: card-payment domain study (background is SEPA/MX, FX, money market) |
| AI/ML in operations | Copilot in IntelliJ; try CloudWatch anomaly-detection alarm |
| 2+ years hands-on cloud | Honest gap: be upfront; point to this hands-on project and the earlier Terraform/AWS project |

## Schedule (4 to 14 Dec)

- Fri 4: cost/billing check; rebuild; AWS Budgets alarm; per-acquirer metric and alarm
- Sat 5: CloudWatch dashboard, SLI/SLO numbers, Logs Insights per acquirer, anomaly-detection alarm
- Sun 6: Flyway + MySQL locally (payments persisted); Aurora concepts
- Mon 7: tracing (trace IDs in JSON logs); SumoLogic vs Logs Insights
- Tue 8: card payments domain: auth/capture/settlement/refund/chargeback/reconciliation, 3DS/SCA, PCI basics, soft vs hard declines, idempotency
- Wed 9: SRE: post-mortem and runbook from my drills; on-call model for a founding team
- Thu 10: Java/Spring and testing Q&A
- Fri 11: messaging (ActiveMQ/IBM MQ/Kafka) and system design "payment service that stays up"
- Sat 12: behavioural STAR stories (incident, mentoring), AI tools, CV lines, questions to ask them
- Sun 13: full mock interview (1 h technical + discussion)
- Mon 14: light review and rest; Terraform version only if time is left

## Notes
- Every AWS session: setup.ps1 at the start, teardown.ps1 at the end.
- PowerShell 5.1 only; JSON to the AWS CLI via files.
