# DekhBhaal

Poultry shed monitoring and caretaker alerts. A phone left in the shed watches its charger; a possible power interruption is meant to alert the caretaker's phone. The shed phone never sounds an alarm.

**The app is not finished: a caretaker cannot receive an alert yet.**

## Status

| Part | What it covers | State |
|---|---|---|
| P0-1 to P0-3 | Language and role, charging detection, offline event storage, background monitoring | In `main` |
| P0-4, P0-5 | Backend core, shed registration, sync, heartbeat | In `main`, never run on AWS |
| P0-6, P0-7 | Caretaker join, alert settings, alert delivery logic, test alert | On branch `p0-6-caretaker-join`, not tested on a phone |
| P0-8 to P0-10 | Responses, escalation, demo | Not started |

## Layout

| Path | Contents |
|---|---|
| `android/` | Kotlin app (Compose, Room), English and Hindi |
| `backend/` | TypeScript Lambdas and the AWS SAM template |
| `docs/` | [Architecture](docs/ARCHITECTURE.md) and [API](docs/API_SPEC.md) |
| `scripts/smoke.ps1` | Smoke test against a deployed stack |

## Build and test

Android (JDK 17 or later; built with 19):

```
cd android
./gradlew testDebugUnitTest assembleDebug lintDebug
./gradlew connectedDebugAndroidTest   # needs a phone; removes the installed app and its data
```

Backend (tests need [DynamoDB Local](https://docs.aws.amazon.com/amazondynamodb/latest/developerguide/DynamoDBLocal.html) on port 8000):

```
cd backend
npm ci
npm run typecheck
npm test
sam build
```

A debug build can point at another HTTPS server with `-Pdekhbhaal.debugApiBaseUrl=https://…/v1/`.

## Before the next implementation (P0-8)

- [ ] **Firebase project** (you create it): register the Android app `com.dekhbhaal.app`, put `google-services.json` in `android/app/` (git-ignored), and keep the service-account key out of the repository.
- [ ] **AWS permission**: `cloudformation:ListStacks` is denied by an organization policy in `ap-south-1`. Ask which regions and services are allowed. Do not change region to get around the policy.
- [ ] **Deploy and smoke test** the backend (`sam deploy`, then `scripts/smoke.ps1`), with a cursor signing secret of 32 characters or more, and the FCM key stored in SSM Parameter Store.
- [ ] **Release server address**: replace the placeholder `prodApiBaseUrl` in `android/app/build.gradle.kts`.
- [ ] **Phone tests for P0-6 and P0-7**, including the database upgrade, then merge that branch into `main`.
- [ ] **Hindi review** by a native reader.
- [ ] **Second phone** (OPPO) for caretaker tests.

## Remaining work

| Task | Needs |
|---|---|
| Push receiver in the Android app (register token, receive alerts) | Firebase |
| P0-8: Acknowledge, Going, Power back, Need help, Resolve, including offline | |
| P0-9: escalation to backups, repeats, charging-resumed message | Deployed backend to verify |
| P0-10: demo runbook and two full rehearsals (English and Hindi) | Firebase, AWS, two phones |
| P1: retry and recovery of failed alerts, alarms | |
| P1: caretaker dashboard, history, offline sync | |
| P1: token revocation, user, preference and policy screens | |
| P1: authorization matrix and platform compatibility passes | |
| Restore cloud access for an already registered shed | API and security design approval |

## Known issues

- Sync stops if an early token refresh is permanently rejected while the current token is still valid.
- The server's open-incident marker handling needs review.
- A heartbeat that hits a transaction conflict returns 403.
- Setup without an `Idempotency-Key` is not throttled.
- A late interruption that completes a placeholder incident is not alerted.
- A full resync after an expired cursor applies no data.
- The pairing code expiry is shown as a raw timestamp.
- SMS and email alerts are not available.
