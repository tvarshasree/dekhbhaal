# AWS pre-deployment checklist

Deployment is postponed until implementation and local testing are complete. Everything below is **NOT VERIFIED**.

## Known blocker
- A service control policy explicitly denies `cloudformation:ListStacks` in `ap-south-1` for the signed-in role.
- The configured region stays `ap-south-1`. It is not changed to get around the policy.

## Ask the account's organization
1. Which regions are allowed, and can `ap-south-1` be allowed?
2. Are the actions below allowed there?
3. Are there required role names, permission boundaries or tags?
4. Is there a spending limit, and when does the account expire?

## Permissions the deploying identity needs
| Service | Used for |
|---|---|
| CloudFormation | create and update the stack and change sets |
| S3 | the SAM artifact bucket (`resolve_s3 = true`) |
| IAM | create 6 named roles and pass them (`CAPABILITY_NAMED_IAM`) |
| Lambda | 4 functions (Node.js 22, arm64); `lambda:InvokeFunction` from the API to `alerttick` |
| API Gateway (HTTP API) | routes and the Lambda authorizer |
| DynamoDB | 12 on-demand tables, their indexes, streams and TTL |
| SQS | 2 queues |
| EventBridge Scheduler | 1 schedule group; one-time schedules that invoke `alerttick` |
| SSM Parameter Store | read the FCM key (SecureString, default `aws/ssm` KMS key) |
| CloudWatch Logs | 5 log groups, 30-day retention |

## Configuration
- `CursorSigningSecret` (32 characters or more), supplied at deploy time and never committed.
- `Stage=dev`.
- The release API URL in the Android build is a placeholder.
- Firebase project, and its service-account key stored by hand as a SecureString at `FcmParameterName` (default `/dekhbhaal/dev/fcm-service-account`). Not created.
- The key loader uses the `@aws-sdk/client-ssm` that ships with the Lambda Node.js runtime; confirm it loads, or add the package to the project.
- The reconciler (P1-1) is not built, so a failed scheduling call is not retried.

## Checks that depend on deployment
- [ ] `sam deploy` succeeds
- [ ] `scripts/smoke.ps1` passes
- [ ] Shed phone registers, syncs queued events and sends heartbeats
- [ ] Caretaker phone joins with a pairing code and saves preferences
- [ ] Token refresh against the deployed API
- [ ] A new incident reaches `notifier` and FCM accepts the push
- [ ] A scheduled step runs `alerttick` at the expected time
- [ ] Test alert request reaches FCM
- [ ] Android push receiver (not built until Firebase exists), sound on a locked phone
