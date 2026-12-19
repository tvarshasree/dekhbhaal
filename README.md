# DekhBhaal

Poultry shed monitoring and caretaker alerts. A phone left in the shed watches its charger; a possible power interruption is meant to alert the caretaker's phone. The shed phone never sounds an alarm.

**The app is not finished.** The backend is deployed and a caretaker phone receives push alerts, but caretakers cannot respond to them yet.

## Status

| Part | What it covers | State |
|---|---|---|
| P0-1 to P0-3 | Language and role, charging detection, offline event storage, background monitoring | In `main` |
| P0-4, P0-5 | Backend core, shed registration, sync, heartbeat | In `main`, deployed, smoke test passed |
| P0-6, P0-7 | Caretaker join, alert settings, alert delivery logic, test alert | In `main`, deployed; caretaker join and test alert passed on a phone |
| Push receiver | Receives alerts and registers the phone with the server | In `main`; test alert and simulated interruption received on a phone |
| P0-8 to P0-10 | Responses, escalation, demo | Not started |

## Layout

| Path | Contents |
|---|---|
| `android/` | Kotlin app (Compose, Room), English and Hindi |
| `backend/` | TypeScript Lambdas and the AWS SAM template |
| `docs/` | [Architecture](docs/ARCHITECTURE.md), [API](docs/API_SPEC.md) and [AWS checklist](docs/AWS_PREDEPLOY_CHECKLIST.md) |
| `scripts/smoke.ps1` | Smoke test against a deployed stack |

## Build and test

Android (JDK 17 or later; built with 19). Push alerts need `android/app/google-services.json` from the Firebase project; without it the app builds but receives none:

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

- [x] **Firebase project** `dekhbhaal`, with the Android app registered. `google-services.json` is git-ignored.
- [x] **Backend deployed** to `ap-southeast-2` (Sydney), with the Firebase service-account key in SSM Parameter Store. `scripts/smoke.ps1` passes.
- [ ] **Release server address**: replace the placeholder `prodApiBaseUrl` in `android/app/build.gradle.kts`.
- [ ] **Remaining phone tests**: a real shed phone and caretaker phone together, alerts on a locked phone and under Do Not Disturb.
- [ ] **Hindi review** by a native reader.
- [ ] **Second phone** (OPPO) for caretaker tests.

## Remaining work

| Task | Needs |
|---|---|
| P0-8: Acknowledge, Going, Power back, Need help, Resolve, including offline | |
| P0-9: escalation to backups, repeats, charging-resumed message | Deployed backend to verify |
| P0-10: demo runbook and two full rehearsals (English and Hindi) | Two phones |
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
