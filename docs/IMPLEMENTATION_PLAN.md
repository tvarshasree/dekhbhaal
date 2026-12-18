# DekhBhaal — Implementation Plan (Proposed, rev 3)

> Status: **PROPOSAL rev 3 — awaiting approval. No application code until approved.**
> Companions: [ARCHITECTURE.md](ARCHITECTURE.md), [API_SPEC.md](API_SPEC.md).
> Guiding rule (brief §11): one complete vertical slice first. The shed detects and persists, the backend receives, then the caretaker is alerted, escalated if needed, and acknowledges.

---

## 1. Priorities

| Priority | Meaning | Contents |
|---|---|---|
| **P0** | Needed for the brief §12 acceptance criteria and §13 demo, plus the review's must-haves (race-safe claims, sequential escalation, offline queues on both phones) | P0-1 … P0-10 |
| **P1** | Required by rev 3 but not needed to *demonstrate* the core flow; built immediately after P0 | P1-1 … P1-6 |
| **P2** | Stretch | P2-1 … P2-3 |

**Honest sizing:** P0 ≈ 26 h, P1 ≈ 12 h, so the full rev 3 scope is ≈ 38 h. Two intense days cover **P0 plus part of P1**. Whatever isn't built is labelled in the app and in `KNOWN_LIMITATIONS.md`, never presented as working. Some rev 3 safety features can't be skipped even under time pressure, so they're inside P0 rather than P1:
- the transaction helper with `syncSeq`/`ShedChanges`, written once at the start;
- the stream DLQ and retry settings;
- the error format;
- log redaction.

---

## 2. Prerequisites (P0-0, mostly you, in parallel with P0-1 … P0-3)

| Item | Owner | Done when |
|---|---|---|
| Latest stable Android SDK platform + build-tools; emulator images API 35 and 37 | you/agent | SDK Manager shows them installed |
| JDK 17 or 21; `JAVA_HOME`, `ANDROID_HOME` | you | `java -version` and `gradlew --version` work |
| Moto G57 Power and OPPO A79 5G: developer options, USB + **wireless** debugging; record exact Android versions (R1) | you | `adb devices` lists both over Wi-Fi |
| Firebase project, Android app `com.dekhbhaal.app`, `google-services.json` | **you** | File in `android/app/`, not in `git status` |
| FCM service-account key → SSM SecureString `/dekhbhaal/dev/fcm-service-account`; delete the local copy | **you** | `aws ssm get-parameter --name … --with-decryption` works (don't print it) |
| AWS CLI v2 + SAM CLI; deployer identity (SSO preferred), region `ap-south-1` | **you** | `aws sts get-caller-identity`, `sam --version` |
| Third device for Backup 1 (phone, or emulator with Google Play) | you | Can install the debug APK |

The agent will not invent credentials. Until these exist, cloud features are labelled **"Not configured"**.

---

## 3. Two-day schedule

### Day 1: local slice plus backend core
| Slot | Item | Est. |
|---|---|---|
| Morning | **P0-1** Android skeleton, roles, EN/HI | 2 h |
| Morning | **P0-2** Detection, incident IDs, Room outbox | 3 h |
| Afternoon | **P0-3** Foreground service, boot, silent shed UI, permissions, checklist | 3 h |
| Afternoon / evening | **P0-4** Backend core (SAM, tables, Tx helper, authorizer, setup/pairing/join, events batch, errors, logging) | 4 h |
| Evening | **P0-5** Shed registration, outbox sync, heartbeat, offline banner | 2 h |

**End of Day 1 gate:** a real unplug on the Moto creates one incident locally, silently. Offline → stays pending; online → exactly one incident in DynamoDB.

### Day 2: caretaker alerting, escalation, demo
| Slot | Item | Est. |
|---|---|---|
| Morning | **P0-6** Caretaker join, FCM token, notification preferences | 2 h |
| Morning | **P0-7** `runStep`: claims, attempts, FCM, step 0, test alert; caretaker suppression rules | 3 h |
| Midday | **P0-8** Offline responses + conditional ack + `INCIDENT_UPDATE` | 2 h |
| Afternoon | **P0-9** Sequential escalation + repeats + charging-resumed policy + race test | 3 h |
| Late afternoon | **P0-10** Demo runbook + two full rehearsals | 2 h |
| Remaining time | **P1** in order P1-1 → P1-6 | up to 12 h |

**End of Day 2 gate:** brief §13 script passes twice (EN and HI) on physical phones, including escalation to Backup 1 and the offline step.

---

## 4. Work items

Each item lists its scope, automated checks, and physical-device checks (D = done when).

### P0-1 Android skeleton, roles, localization (2 h)
- Gradle (Kotlin DSL, version catalog): Compose, AppCompat, Room, WorkManager, Retrofit, kotlinx.serialization, FCM. `applicationId com.dekhbhaal.app`, minSdk 26, targetSdk 36.
- Language → Role → home placeholders; language in DataStore, applied immediately; `locales_config.xml`.
- Error-code → string mapping for every `code` in API_SPEC §2 (EN + HI).
- Tests: string key and format-argument parity; lint `HardcodedText` = error.
- **Merged-manifest check:** record every permission in `docs/DEVICE_TEST_LOG.md`; confirm `WAKE_LOCK` comes only from libraries.
- **D:** `assembleDebug testDebugUnitTest lint` pass; language switch is instant and survives restart on both phones at the largest font size.

### P0-2 Detection, incident IDs, outbox (3 h)
- `ChargingStateMachine` (5 s configurable debounce), open-incident persistence, `CHARGING_RESUMED` (not resolved), restart/boot reconciliation, `detectedLate`.
- Room `shed_incidents`, `events`; incident + event in one transaction.
- Unit tests: flicker < 5 s → 0; unplug → 1 incident + 1 event; simulated process restart while unplugged → still 1; unplug/replug/unplug → 2; reboot while unplugged → 1 with `detectedLate`.
- **D:** tests pass; a real unplug on the Moto creates exactly one incident.

### P0-3 Foreground service, boot, silent UI, permissions, checklist (3 h)
- `ChargingMonitorService` (`specialUse` + subtype property, `ServiceCompat.startForeground`), started from a UI tap, `BOOT_COMPLETED` or `MY_PACKAGE_REPLACED`; catch `ForegroundServiceStartNotAllowedException`.
- Silent shed channels; unit test asserts `sound == null` and vibration off.
- Status card states; notification-denied warning; optional battery-optimization item (Allow/Skip → "Reduced reliability"); OEM guidance; direct-boot note (R8).
- Checklist (brief §10) in EN + HI.
- **D:** monitoring survives 30 min screen-off and a reboot (after unlock); unplug → incident, **no sound or vibration** with volume at max.

### P0-4 Backend core (4 h)
- SAM: HTTP API, Lambda authorizer (60 s cache, `currentTokenHash` + `previousTokenHash` grace, revocation override), `api`, `notifier` (non-sending stub), 11 tables per ARCHITECTURE §8.1 (`SetupIdempotency` 90 d retention, 24 h recovery window), `Incidents` stream mapping **with** `INSERT` filter, bisect, 5 retries, 1 h age, `ReportBatchItemFailures` (`record.eventID`), and SQS DLQ (`DestinationConfig.OnFailure`); scheduler group; per-function IAM roles and log groups (30-day retention).
- `lib/txn.ts`: the shared transaction helper (permanent `Events` `attribute_not_exists(eventId)`, `syncSeq` condition + incident update + `ShedChanges` put, 5× bounded jittered retry → `409 CONFLICT`).
- `lib/errors.ts` (API_SPEC §2 format incl. `409 SETUP_ALREADY_COMPLETED` & `410 SETUP_RECOVERY_EXPIRED`), `lib/logger.ts` (JSON with redaction), `lib/cursor.ts` (HMAC-signed `pageToken` + retained-history `410 CURSOR_EXPIRED`).
- Routes:
  - `setup/shed` (`Idempotency-Key` + `recoverySecretHash`, max 5 recovery rotations in 24 h, separate 5-failed-attempt lockout, zero plaintext tokens);
  - `devices/refresh` (concurrency-safe `tokenVersion` + `refreshOpId` idempotency, non-extending 5-min grace);
  - `pairing-code` (`SHED_OWNER` only, single use, 15 min, atomic max 3 active);
  - `caretakers/join` (`RateLimits` + route throttle, explicit expiry check);
  - `events/batch` (`SHED_DEVICE` only, per-event partial batch results, `AWAITING_INTERRUPTION` placeholder + late-interruption reconciliation preserving ack/resolve);
  - `incidents` list (signed `pageToken`), `incidents/{id}`.
- Vitest against **DynamoDB Local JAR** (via JDK 19; tests transaction/conditional writes only — separate from deployed AWS smoke tests):
  - duplicate `eventId` (>10 min simulated) → `duplicate`; duplicate `CHARGING_RESUMED` preserves earliest timestamp;
  - `AWAITING_INTERRUPTION` placeholder excluded from `alertPending-index` & escalation; late interruption reconciles `openedAt` & `placeholder=false` while preserving `ACKNOWLEDGED`/`RESOLVED`; missing-interruption placeholder remains valid;
  - partial batch: mixed `accepted`/`rejected` (`200`), and committed + `syncSeq` conflict exhaustion (`409`) retry returning `duplicate`;
  - concurrent mutations → contiguous `ShedChanges` seqs with no gaps;
  - simultaneous `devices/refresh` (1 wins, 1 rejected), `previousTokenHash` retry with same vs different `refreshOpId`, grace expiry (`401`), revocation overriding both tokens;
  - `setup/shed` recovery replay (max 5 in 24 h), missing/wrong secret (`409` + 5-attempt lockout), expired >24 h (`410`);
  - pairing code concurrent max-3, reused → 409, expired (even before TTL delete) → 410;
  - `SHED_OWNER` vs `SHED_DEVICE` vs `CARETAKER` vs cross-shed authz; 6th failed join from one IP → 429;
  - cursor expiry (`410 CURSOR_EXPIRED`) while >30 d `ShedChanges` row still physically exists;
  - `notifier` stub `batchItemFailures` (`record.eventID`) & log redaction.
- **D (deployed AWS, separate from DynamoDB Local):** `sam deploy` succeeds in `ap-south-1`; `scripts/smoke.ps1` (explicit `-Profile`, `ap-south-1`, unique IDs, redacted output) passes against the deployed stage.

### P0-5 Shed registration, sync, heartbeat (3 h)
- **Backend additions (`OwnerSessions`, heartbeat, status):**
  - Separate `OwnerSessions` DynamoDB table (PK `ownerCredentialId`, GSIs `currentTokenHash-index` / `previousTokenHash-index`, 7 d TTL, `tokenVersion`, `lastRefreshOpId`, `revokedAt`) + least-privilege `authorizer` & `api` IAM ARNs (never `*`).
  - `POST /setup/shed`: returns both `deviceToken` (`SHED_DEVICE`, `Devices`, 30 d) and `ownerToken` (`SHED_OWNER`, `OwnerSessions`, 7 d); recovery rotates **both** credentials + updates `recoverySuccessCount` in one transaction and rolls back cleanly with no partial rotation if either credential is revoked.
  - `POST /devices/refresh`: supports proactive `ownerToken` and `deviceToken` refresh independently using `refreshOpId` + 5-min grace; owner refresh never mutates `Devices` hashes, `tokenVersion`, or grace deadlines.
  - `POST /sheds/{shedId}/heartbeat` (`SHED_DEVICE` only, inactive device → `403 FORBIDDEN_ROLE`, strict `monitoringState` enum) & `GET /sheds/{shedId}/status` (server-side `heartbeatStatus` `FRESH`/`STALE`/`NEVER` at 45-min threshold without overwriting `monitoringState`).
- **Android client (`SecureCredentialStore`, networking, UI, workers):**
  - `SecureCredentialStore` backed by `AndroidKeyStore` for tokens, owner credentials, and temporary `recoverySecret` (erased only after both tokens and DataStore metadata save); Keystore failure preserves Room outbox and prompts re-auth. Ordinary settings stay in `SettingsStore` (DataStore).
  - Retrofit + OkHttp + `kotlinx.serialization`: release builds use a fixed HTTPS production endpoint (no cleartext HTTP allowed); debug builds may configure local/staging HTTPS endpoints.
  - Setup screen → `setup/shed` + pairing-code screen (using `ownerToken` only) for Primary / Backup 1 / Backup 2.
  - Proactive refresh workers/checks for `deviceToken` and `ownerToken`; preserves `PENDING` outbox rows during token expiry/revocation/reauth.
  - `OutboxSyncWorker` (unique work, `NetworkType.CONNECTED`, backoff + `429 Retry-After`, process-death safe): only `accepted`/`duplicate` → `SYNCED`; `rejected` kept for diagnostics; `410 CURSOR_EXPIRED` triggers full `/sync` without marking events `REJECTED` or discarding `PENDING` events.
  - `HeartbeatWorker` (15-min periodic minimum floor — documented best-effort + opportunistic triggers), inspecting actual `ChargingMonitorService` state; fresh heartbeat UI/docs never imply charging monitoring health.
  - Offline banner + `ApiErrorMapper` updated for `SETUP_ALREADY_COMPLETED` and `SETUP_RECOVERY_EXPIRED`.
- **Automated Tests:**
  - Backend (Vitest + DynamoDB Local JAR): `OwnerSessions` vs `Devices` isolation, independent owner/device refresh & grace non-extension, atomic recovery rollback when either credential is revoked, inactive-device heartbeat `403`, `heartbeatStatus` (`FRESH`/`STALE`/`NEVER`) separate from `monitoringState`.
  - Android (`MockWebServer`, `WorkManagerTestInitHelper`, unit tests): Keystore failure preserving outbox, crash before recovery wipe, lost refresh response retry, offline token expiry preserving `PENDING` events, process death mid-batch → `duplicate` idempotency, `410 CURSOR_EXPIRED` resync preserving `PENDING` events, duplicate worker enqueue idempotency, `429 Retry-After` timing, `HeartbeatWorker` service-failure (`UNAVAILABLE`) reporting.
- **D (Moto):** online unplug → incident in DynamoDB within ~10 s; airplane mode → `PENDING` + banner → reconnect → exactly one incident; swipe app away while pending → still syncs; `OWNER` pairing code works while `DEVICE` telemetry token cannot call `pairing-code`.

### P0-6 Caretaker join and preferences (2 h)
- Join → `POST_NOTIFICATIONS` → `register-token` → preferences (default/custom sound, vibration; SMS/email "Not available in this version").
- `AlertChannelManager`: a channel per combination, recreate on change, read back the effective settings.
- Red "Alerts are OFF" banner when notifications are denied; `notificationsEnabled` reported to the server.
- **D (OPPO):** caretaker stored with rank and FCM token; changing preferences changes the actual sound.

### P0-7 Alert delivery, test alert, suppression (3 h)
- `lib/runStep.ts`: conditional step claim (ARCHITECTURE §9.4) → `NotificationAttempts` `SCHEDULED` → FCM → `SENT`/`FAILED` → state transition (§10) → schedule next step.
- `notifier` → `runStep(id, 0)`. `alertTick` hosts `runStep` and test alerts (`api` invokes it; `api` has no FCM key).
- Caretaker `MessagingService` with rules 1–4 (ARCHITECTURE §6.3): `seen_attempts`, silence for acked incidents, `tag = incidentId`.
- Tests:
  - the same stream record twice → one attempt, one FCM call (FCM mocked);
  - all FCM fail → `ALERT_FAILED`, then a later accepted retry → `ALERT_REQUESTED`;
  - Android unit tests for rules 1–4.
- **D:** OPPO locked + backgrounded: test alert plays the chosen sound, and a real Moto unplug alerts the OPPO with shed name, wording and time. The Moto stays silent.

### P0-8 Responses, conditional ack, offline (2 h)
- Response buttons from the notification and the detail screen; `response_outbox` + `ResponseUploadWorker`; Sent ✓ / Waiting ⏳.
- Backend: `acknowledge`, `actions` (first one acknowledges), `resolve`. All are conditional and transactional, idempotent on `clientActionId`, delete the pending schedule, and fan out `INCIDENT_UPDATE`.
- **D:** ack while the OPPO is offline → notification cleared, no further sound → reconnect → one `ackAt` in DynamoDB → Moto history shows "Acknowledged by Suresh at 10:47".

### P0-9 Sequential escalation, repeats, charging resumed (3 h)
- `lib/alertPlan.ts` (pure): ladder Primary → B1 → B2 at `ackTimeoutMin`, then `maxAttempts` repeat rounds at `repeatIntervalMin`; frozen at creation; defaults 5 / 5 / 3 / false.
- Deterministic schedules `{incidentId}-s{k}` (`ConflictException` = success) and `stepDue-index` maintenance.
- `CHARGING_RESUMED`: sets `chargingResumedAt`, sends a `RESUMED_INFO` push, **doesn't resolve**, escalation continues unless `stopEscalationOnChargingResumed`.
- Tests:
  - plan timelines for 0/1/2 backups match ARCHITECTURE §9.2;
  - **race test:** ack and step claim fired concurrently 200× against DynamoDB Local → never a claimed step after `ackAt`;
  - late schedule after ack → no send;
  - duplicate scheduler invocation → one send;
  - charging resumed → info push, incident still open, escalation continues; with the flag → stops;
  - `ALERT_FAILED` → backup accepted → `ESCALATED`.
- **D (3 devices, demo policy 1 / 1 / 2):** OPPO (P) at 0 → Backup 1 at ~1 min → repeats; an ack at any point stops everything. With the OPPO's app force-stopped, escalation still happens.

### P0-10 Demo runbook and rehearsal (2 h)
`DEMO_RUNBOOK.md`, `PHYSICAL_SETUP_CHECKLIST.md` (EN + HI), `KNOWN_LIMITATIONS.md` (all 7 limitations), `SETUP.md` (env vars, deploy steps). Two full brief §13 rehearsals (EN, HI), including the offline step and the escalation demo.

### P1-1 Recovery: reconciler, redrive, alarms (2 h)
- `reconciler` (2 min): stuck `ALERT_PENDING`, overdue steps, `SCHEDULED`/retryable `FAILED` attempts (max 3 retries) → async invoke `alertTick`.
- `scripts/redrive.ps1`; CloudWatch alarms and dashboard (ARCHITECTURE §11); EMF metrics.
- **D:** manually delete a pending schedule → reconciler sends that step within ~4 min. Drop a stream record (disable the mapping, create an incident, re-enable after 1 h, or simulate) → reconciler alerts. DLQ alarm fires on a forced failure.

### P1-2 Change-log sync, offline dashboards, history paging (3 h)
- `GET /sync` (cursor, first sync, `CURSOR_EXPIRED` resync); `CaretakerSyncWorker`/`ShedSyncWorker` on open, after a push, and periodically.
- Caretaker dashboard: offline banner, last sync time, shed last-heard, New vs Responded. Paged history.
- Tests: concurrent writes + paging never skip a seq; a cursor applied after a Room commit only; resync keeps unsent responses.
- **D:** in airplane mode the OPPO shows past incidents, last sync time and the offline banner.

### P1-3 Token rotation and revocation (2 h)
- `devices/refresh` with a 5-minute grace period and `TOKEN_ROTATED`; daily refresh check; revocation behaviour on both phones (ARCHITECTURE §12.3); revoked devices skipped in open plans.
- **D:** remove Backup 1 → its next API call gets 401 within 60 s → it receives no further alerts → the app shows the re-join screen with history still readable.

### P1-4 User, preference and policy APIs + screens (2 h)
`users/me`, `users/me/preferences` (language round-trip after re-join), caretaker list with rank/order and "alerts off" indicator, alert-policy screen (incl. `stopEscalationOnChargingResumed`).

### P1-5 Authorization matrix test (1.5 h)
Every route × {SO, primary, backup, other shed, revoked, expired, rotated, no token} per API_SPEC §6. Plus a secrets scan of the repo and a check that IAM policies have no `*` resources.

### P1-6 Platform compatibility pass (1.5 h)
Android 15 (API 35) and Android 17 emulators: install, localization, permission flows, FGS start from boot, simulated charging. Physical results only from the Moto/OPPO. Everything recorded in `DEVICE_TEST_LOG.md`.

### P2 Stretch
1. On-device read-aloud of setup prompts (`TextToSpeech`, EN/HI, optional).
2. Shed-phone low-battery-while-unplugged event.
3. Direct-boot-aware monitoring.

Outside MVP entirely: SMS, email, voice input, temperature sensors/entry, Cognito, Bluetooth.

---

## 5. Folder structure

```
dekhbhaal/
├─ README.md
├─ .gitignore            # google-services.json, *.jks, local.properties, samconfig.toml, .aws-sam/, node_modules/, .idea/
├─ docs/
│  ├─ ARCHITECTURE.md, API_SPEC.md, IMPLEMENTATION_PLAN.md
│  ├─ SETUP.md, DEMO_RUNBOOK.md, PHYSICAL_SETUP_CHECKLIST.md, DEVICE_TEST_LOG.md, KNOWN_LIMITATIONS.md
├─ android/
│  ├─ settings.gradle.kts, build.gradle.kts, gradle/libs.versions.toml
│  └─ app/src/
│     ├─ main/java/com/dekhbhaal/app/
│     │  ├─ DekhBhaalApp.kt, MainActivity.kt, AppContainer.kt
│     │  ├─ core/       Role, LocaleManager, Clock, Ids, Connectivity, PermissionState, NotificationChannels, ApiErrorMapper
│     │  ├─ data/local/ AppDatabase, ShedIncident*, Event*, CaretakerIncident*, SeenAttempt*, ResponseOutbox*, SyncCursor
│     │  ├─ data/prefs/ SettingsStore (role, language, ids, tokens, prefs, policy)
│     │  ├─ data/remote/ DekhBhaalApi, AuthInterceptor (rotation), dto/
│     │  ├─ shed/monitor/ ChargingMonitorService, ChargingStateMachine, BootReceiver
│     │  ├─ shed/sync/  OutboxSyncWorker, HeartbeatWorker, ShedSyncWorker, TokenRefreshWorker
│     │  ├─ shed/ui/    Setup, Home, History, Caretakers, PairingCode, AlertPolicy
│     │  ├─ caretaker/push/ CaretakerMessagingService, AlertGate (rules 1–4), AlertNotifier, AlertChannelManager
│     │  ├─ caretaker/sync/ ResponseUploadWorker, CaretakerSyncWorker, TokenUploadWorker
│     │  ├─ caretaker/ui/ Join, Dashboard, IncidentDetail, NotificationPrefs
│     │  ├─ setup/      Language, Role, Checklist, TestAlert
│     │  └─ ui/         theme, components (BigButton, StatusCard, OfflineBanner, StepList)
│     ├─ main/res/      values/, values-hi/, raw/alert_tone.ogg, xml/locales_config.xml
│     ├─ test/          state machine, AlertGate, string parity, channel config, error mapping
│     └─ androidTest/   Room, WorkManager
├─ backend/
│  ├─ template.yaml     # API, authorizer, api/notifier/alertTick/reconciler, 10 tables, stream mapping + DLQs, scheduler group, alarms, IAM
│  ├─ samconfig.toml.example, package.json, tsconfig.json
│  ├─ src/handlers/     authorizer.ts, api.ts, notifier.ts, alertTick.ts, reconciler.ts
│  ├─ src/routes/       setup, pairing, join, users, devices, caretakers, sheds, policy, events, incidents, sync, testAlert
│  ├─ src/lib/          txn.ts, runStep.ts, alertPlan.ts, transitions.ts, claims.ts, fcm.ts, scheduler.ts,
│  │                    auth.ts, authz.ts, rateLimit.ts, cursor.ts, errors.ts, logger.ts, metrics.ts, validation.ts
│  ├─ test/             vitest + DynamoDB Local
│  └─ events/           sample payloads
└─ scripts/             smoke.ps1, redrive.ps1, adb-helpers.ps1
```

---

## 6. Physical-device test matrix

A = Moto G57 Power (shed). B = OPPO A79 5G (caretaker, primary). C = third phone or Play-enabled emulator (Backup 1). All three use wireless adb so A can be unplugged while logging (`adb -s <A> logcat -s DekhBhaal:*`). `dumpsys battery unplug/reset` is for iteration only; **every charging test is repeated with a real cable pull**.

| Item | Test | Pass |
|---|---|---|
| P0-1 | A, B: Hindi → English → restart; largest font + display size | Switches instantly, persists, no clipped Devanagari |
| P0-2 | A: unplug 10 s · re-plug < 5 s · unplug/replug/unplug · unplug + force-stop + reopen | 1 · 0 · 2 · still 1 incident |
| P0-3 | A: monitoring on, 30 min screen off, unplug · reboot plugged then unlock then unplug · volume max | Incident each time; **A silent**; Monitoring after reboot+unlock |
| P0-3 | A: deny notifications · skip battery optimization | Warning card · "Reduced reliability"; events still recorded |
| P0-4 | `smoke.ps1` | All cases pass |
| P0-5 | A online unplug · airplane-mode unplug → wait → reconnect · swipe app away while pending | Synced · banner then single sync · still syncs |
| P0-5 | A in airplane mode ~50 min | B/A show "Shed phone not heard from since …" (timing approximate) |
| P0-6 | B: change custom+vibration → default, no vibration · deny notifications | Effective sound changes · red banner; owner sees "alerts off" |
| P0-7 | B locked/backgrounded: test alert · real A unplug | Sound/vibration per preference; shed name, wording, time; A silent |
| P0-7 | B: DND default, then channel "Override DND" | Record actual behaviour; no false claims |
| P0-8 | B offline: acknowledge → reconnect · tap twice | No more sound immediately; "Waiting" → "Sent"; one `ackAt`; A shows Acknowledged |
| P0-9 | Policy 1/1/2; ignore all | B at 0, C at ~1 min, repeats to B+C, then stop with "No response after all reminders" |
| P0-9 | C acks seconds before the next step is due | No further pushes; attempts table shows the rejected claim; any late push is silent on B |
| P0-9 | Force-stop B's app, leave unacked | C still alerted (server-side) |
| P0-9 | Unplug A, then re-plug before anyone acks | Info push "Charging resumed"; incident **open**; escalation continues |
| P0-9 / P1-4 | Change language on B while an incident is open | Detail screen, dashboard and the next reminder render in the new language |
| P0-10 | Brief §13 ×2 (EN, HI) + offline step + escalation | All steps pass |
| P1-1 | Delete a pending schedule in the console | Reconciler sends the step within ~4 min |
| P1-2 | B airplane mode | Past incidents, last sync time, offline banner |
| P1-3 | A removes C | C: 401 within 60 s, no further alerts, re-join screen, history readable |
| P1-6 | API 35 + API 37 emulators | Install, language, permissions, boot start recorded |

Automated checks after every item (exact commands and results reported):
```
cd android ; .\gradlew assembleDebug testDebugUnitTest lint
cd android ; .\gradlew connectedDebugAndroidTest
cd backend ; npm test ; sam validate --lint ; sam build
```

---

## 7. Risks

| Risk | Mitigation |
|---|---|
| Scope (≈ 38 h) vs two days | P0/P1 split; P0 gates at end of each day; unbuilt items labelled |
| Transaction contention on `Sheds.syncSeq` | One shed, low write rate; bounded jittered retry; `409 CONFLICT` only after 5 retries |
| Claim/ack race | Conditional writes on one item; 200× concurrency test; residual in-flight push silenced on the phone |
| Lost stream records or schedules | Retries, bisect, DLQs, reconciler, alarms |
| Motorola/OPPO background limits | Optional exemption + guidance; heartbeat-based "not heard from"; restart reconciliation; early physical tests |
| Reboot with a secure lock screen | Checklist recommendation (R8); limitation 3 |
| Heartbeat delays | Best-effort wording; 45-min threshold; no exact-timing promises |
| FCM data message not delivered (force-stop, off, offline) | Server repeats/escalates; limitation 7; honest "Alert requested" |
| Channel sound immutable | Channel per preference combination |
| Pairing-code guessing | Single use, 15 min, ≤ 3 active, per-IP and global limits |
| Secrets in logs | Redacting logger + unit test; no header logging |
| Android 16/17 behaviour changes | Physical Moto (16), emulator 17; results recorded, not assumed |
| Credentials late | P0-1 … P0-3 fully local; prerequisites in parallel |
| Venue network | Mobile hotspot backup; rehearsals |
