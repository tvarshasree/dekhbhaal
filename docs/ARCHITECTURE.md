# DekhBhaal — Architecture (Proposed, rev 3)

> Status: **PROPOSAL rev 3 — awaiting approval.** No application code has been written.
> Source of truth: *DekhBhaal AI Coding Agent Hackathon Brief*, sections 9–15 (the only sections available). Sections 1–8 will be reviewed if they become available.
> Companion documents: [API_SPEC.md](API_SPEC.md) (endpoints, errors, retries, pagination) and [IMPLEMENTATION_PLAN.md](IMPLEMENTATION_PLAN.md) (prioritized two-day plan, device tests).

### What changed in rev 3
| # | Review item | Where |
|---|---|---|
| 1 | Separate `NotificationAttempts` table (and `ResponseActions`) | §8.1 |
| 2 | Race-safe scheduling and acknowledgement via conditional writes + idempotency keys | §9.4 |
| 3 | Idempotent notification processing; stream retries, DLQ, reconciler | §9.5 |
| 4 | Sequential escalation Primary → Backup 1 → Backup 2; repeats independently configurable | §9.2 |
| 5 | Offline caretaker acknowledgement; suppression of late/duplicate alarms | §6.3 |
| 6 | Every incident state transition, including recovery from `ALERT_FAILED` | §10 |
| 7 | Gap-free sequence-number sync cursor instead of `updatedAt` | §8.3, API_SPEC §5 |
| 8 | Foreground-service, permission and boot rules checked against targetSdk 36 / Android 15–17 | §5.4, §7 |
| 9 | Heartbeat timing is best-effort | §5.5 |
| 10 | API error format, retry rules, CloudWatch monitoring, stream recovery, device revocation | API_SPEC §2–4, §9.5, §11, §12.3 |
| 11 | Charging restoration never auto-resolves; escalation continues by default | §9.3 |
| 12 | SMS, email, voice input, temperature sensors outside MVP | §15 |
| 13 | All non-negotiable requirements preserved | §2 |
| — | Earlier review: WAKE_LOCK not declared unless needed, token rotation, pairing-code brute-force protection, log redaction, limitation 7, language-switch test, R1–R5 resolved | §7, §12, §13, §14 |

---

## 1. Repository reconnaissance (2026-12-17)
Greenfield: one commit with `README.md`; this proposal added `docs/`. Toolchain present: JDK 19, Node 24, Python 3.14, adb. Android SDK has platform 33 only. Missing: latest SDK platform, JDK 17/21, AWS CLI v2, SAM CLI. Devices: **Shed = Motorola Moto G57 Power** (Android 16, to verify), **Caretaker = OPPO A79 5G** (version to verify).

---

## 2. Non-negotiable invariants

| # | Invariant | Enforcement |
|---|---|---|
| I1 | Shed phone monitors charging, sends events | Monitoring service exists only in Shed mode; detection is on-device and offline |
| I2 | **Shed phone never produces an emergency alarm sound** | Shed channels have `sound=null`, vibration off (unit-tested); no audio APIs in shed code; alert pushes ignored in Shed mode; backend never targets shed devices with alerts (role check) |
| I3 | Caretaker phone receives and plays the alert | Caretaker channel built from the caretaker's preference; test alert in setup |
| I4 | **Local events persisted before any network attempt** | Room transaction commits before sync work is enqueued |
| I5 | Offline events sync when connectivity returns | Room outbox + WorkManager (network constraint, backoff, survives reboot) |
| I6 | **Backend controls escalation** | Alert plan, scheduling and stop decisions are server-side (EventBridge Scheduler + Lambda); nothing depends on the caretaker app running |
| I7 | Hindi and English | All strings in resources, key-parity tests, codes (not prose) in push payloads |
| I8 | Charging interruption ≠ confirmed mains failure | Type `POSSIBLE_POWER_INTERRUPTION`; wording "Charging stopped — possible power interruption" everywhere |
| I9 | No alert is claimed after an acknowledgement | Conditional claim on the incident before every send (§9.4) |
| I10 | Honest delivery states | "Alert requested" means FCM accepted; never "caretaker alerted/heard" |

---

## 3. Confirmed decisions
| # | Decision |
|---|---|
| Q1 | Build from brief §9–15 |
| Q2 | One app, roles Shed / Caretaker chosen at setup; **backend enforces role-based access** |
| Q3 | `com.dekhbhaal.app` |
| Q4 | minSdk 26, **targetSdk 36**, compileSdk latest stable; Android 15/16/17 compatibility |
| Q5 | Demo bearer tokens + pairing codes, no Cognito; expiry, rotation, revocation; role + shed-membership checks on every protected route |
| Q6 | User's AWS account, `ap-south-1`; deploy credentials only on the developer machine |
| Q7 | New Firebase project; FCM; `google-services.json` in the app (git-ignored); FCM private key only in SSM |
| Q8 | Node.js 22 + TypeScript; API Gateway, Lambda, DynamoDB, EventBridge Scheduler |
| Q9 | SMS, email, voice input deferred. **Sequential backup escalation and repeats: MVP**, configurable |
| Q10 | 5 s debounce, configurable; one interruption event per confirmed disconnection |
| R1 | Verify installed Android versions on both phones before M3 |
| R2 | Emulators for Android 15/17 compatibility; physical phones for hardware behaviour |
| R3 | `repeatIntervalMin = 5`, `maxAttempts = 3` |
| R4 | Charging resumed: info push, incident stays open, **escalation continues** unless the farmer enables "stop escalation when charging resumes" |
| R5 | Temperature: outside MVP |

---

## 4. System overview

```mermaid
flowchart LR
  subgraph SHED["Shed phone — Shed mode (silent)"]
    RCV[Power receiver] --> SM[ChargingStateMachine<br/>5 s debounce, incidentId]
    SM -->|1 persist first| RDB[(Room: incidents + event outbox)]
    RDB -->|2 enqueue| WM[WorkManager: OutboxSync, Heartbeat, Sync]
    FGS[ChargingMonitorService<br/>FGS specialUse, silent notification] --- RCV
  end
  subgraph AWS["AWS ap-south-1"]
    APIGW[HTTP API + Lambda authorizer] --> API[api Lambda]
    API -->|TransactWrite| DDB[(DynamoDB)]
    DDB -- Incidents stream INSERT --> NOT[notifier]
    NOT --> FCMK[(SSM: FCM key)]
    NOT --> SCH[EventBridge Scheduler<br/>one schedule per step]
    SCH --> TICK[alertTick]
    TICK --> FCMK
    REC[reconciler, every 2 min] -->|async invoke| TICK
    NOT -. failures .-> DLQ1[(SQS notifier DLQ)]
    SCH -. failures .-> DLQ2[(SQS alertTick DLQ)]
  end
  subgraph CARE["Caretaker phone — Caretaker mode (audible)"]
    FMS[MessagingService] --> GATE{Already acked or<br/>attempt seen?}
    GATE -- no --> NOTIF[Alert channel: sound/vibration per preference]
    GATE -- yes --> SILENT[Update silently]
    NOTIF --> RESP[Respond: Acknowledge…]
    RESP --> CRDB[(Room: incidents + response outbox)]
  end
  WM -->|events/batch| APIGW
  NOT -->|FCM HTTP v1| FCM((FCM))
  TICK --> FCM
  FCM --> FMS
  CRDB -->|acknowledge / actions| APIGW
```

---

## 5. Shed phone

### 5.1 Detection (fully offline)
- `ChargingMonitorService` registers a runtime receiver for `ACTION_POWER_CONNECTED`/`DISCONNECTED` and reads sticky `ACTION_BATTERY_CHANGED`. (Manifest receivers can't get these broadcasts since Android 8.)
- `ChargingStateMachine` (pure Kotlin): `CHARGING` → `DISCONNECT_PENDING` (debounce, default 5 s) → `INTERRUPTED`.
  - Reconnect within debounce → nothing recorded.
  - Debounce expires → generate `incidentId`, persist the **open incident**, record `POSSIBLE_POWER_INTERRUPTION` (`eventId`, `incidentId`) in one Room transaction.
  - Reconnect while open → record `CHARGING_RESUMED` with the same `incidentId`. The local incident is marked "charging resumed", **not resolved**.
- **Restart safety:** on service start, boot or app update, load the persisted open incident. Still not charging with an open incident → no new incident. No open incident, last known `CHARGING`, now not charging → one incident with `detectedLate=true`.

### 5.2 Local data
- `shed_incidents`: `incident_id` PK, `opened_at`, `charging_resumed_at`, `server_state`, `ack_by`, `ack_at`, `resolved_at`.
- `events` outbox: `event_id` PK, `incident_id`, `type`, `occurred_at_ms`, `tz`, `elapsed_realtime_ms`, `boot_count`, `battery_pct`, `plug_type_before`, `detected_late`, `sync_state` (`PENDING`/`SYNCED`/`REJECTED`), `attempts`, `last_error_code`.
- `sync_cursor`: last applied change sequence (§8.3).
- `monitor_state` (single row, added in P0-2): `last_plugged_in`, `last_plug_type`, `updated_at_ms`. The last *confirmed* charger state, so a restart can tell "missed an unplug" (→ one incident, `detectedLate`) from "first run" (→ nothing). An incident counts as open while `charging_resumed_at` and `resolved_at` are both empty; the check and the insert run in one transaction, so at most one is open.

### 5.3 UI
One primary action per screen, ≥56 dp targets, large text, short sentences (suitable for later read-aloud), minimal typing.
- **Status states:** Monitoring · Charging stopped · Sync pending · Synced · Alert sent/requested · Acknowledged · Monitoring unavailable.
- **Offline banner:** "No internet. The event is saved on this phone. Caretakers cannot be alerted until the connection returns."
- **Revoked device:** "This phone was removed from the shed. Monitoring continues on this phone, but caretakers cannot be alerted. Set up again."

### 5.4 Foreground service, permissions and boot: rule check (targetSdk 36)

| Platform rule | Applies from | Our handling |
|---|---|---|
| FGS must declare a type; `specialUse` requires `FOREGROUND_SERVICE_SPECIAL_USE` and a `PROPERTY_SPECIAL_USE_FGS_SUBTYPE` property | Android 14 (API 34) | **Provisional** `foregroundServiceType="specialUse"`, subtype describing continuous charging-connection monitoring on a dedicated shed phone; `ServiceCompat.startForeground(…, FOREGROUND_SERVICE_TYPE_SPECIAL_USE)`; handle `ForegroundServiceStartNotAllowedException`, `ForegroundServiceTypeException`, and `SecurityException` explicitly. **Google Play approval for `specialUse` is not guaranteed.** |
| Background FGS starts blocked except listed exemptions | Android 12 (API 31) | Start only from a user tap (foreground) or from `BOOT_COMPLETED` / `MY_PACKAGE_REPLACED` (exempt); catch `ForegroundServiceStartNotAllowedException` and show "Monitoring unavailable — open the app" |
| `BOOT_COMPLETED` may not start `dataSync`, `camera`, `mediaPlayback`, `phoneCall`, `mediaProjection`, `microphone` FGS | Android 15 (API 35) | `specialUse` is not on the list → allowed. Verified on the Moto (Android 16) and the API 35 emulator |
| `dataSync` FGS limited to 6 h per day | Android 15 | Not used (this is why `dataSync` was rejected) |
| Users can dismiss FGS notifications; Task Manager can stop the app | Android 13/14 | Monitoring continues after dismissal; a stop via Task Manager surfaces through heartbeat → "Monitoring unavailable" |
| `BOOT_COMPLETED` arrives only after the first unlock (direct boot) | Android 7+ | **Limitation:** after a reboot, monitoring resumes only once the shed phone is unlocked. The checklist recommends no secure lock screen on the dedicated shed phone, or unlocking after reboot. Direct-boot-aware storage is deferred. **Force-stop limitation:** if the user Force Stops the app in Settings, Android places the package in the `stopped` state and delivers neither `BOOT_COMPLETED` nor `MY_PACKAGE_REPLACED` until the user manually opens the app again. |
| `POST_NOTIFICATIONS` runtime permission | Android 13 | The FGS still runs if denied, but its status notification is hidden → warning in app (§7) |
| Android 16 (API 36) | Android 16 | No known change affecting `specialUse` FGS or power broadcasts at the time of writing; confirmed by physical test on the Moto, recorded in `DEVICE_TEST_LOG.md` |
| Android 17 | Android 17 | Checked on an emulator against the release behaviour-changes list before the demo; results recorded, nothing assumed |

The notification permission and the foreground-service permissions are separate: granting one doesn't grant the other, and both are checked independently.

### 5.5 Heartbeat (best-effort)
- `HeartbeatWorker`: WorkManager periodic work, **15 min minimum interval** (Android's floor). Doze, OEM policies and battery saver can delay it. **Timing is not guaranteed**; nothing promises five-minute or exact execution.
- Extra opportunistic heartbeats: on monitoring start, on each charging transition, and when connectivity returns. Always reports actual observed service/monitoring state (`MONITORING` / `STOPPED` / `UNAVAILABLE` / `NOT_STARTED`), never raw `monitoringEnabled` intent.
- Server: `GET /sheds/{id}/status` returns `lastHeartbeatAt`, reported `monitoringState`, and a separately calculated `heartbeatStatus` (`FRESH` / `STALE` / `NEVER` using a **45-minute** threshold = 3 × nominal interval). **`STALE` never overwrites `monitoringState`**, and a **`FRESH` heartbeat never guarantees that charging detection is healthy** — it only shows recent network/WorkManager contact. When `heartbeatStatus == STALE`, the app displays **"Shed phone not heard from since 10:42"**.

---

## 6. Caretaker phone

### 6.1 Local store (offline-first)
`caretaker_incidents`: `incident_id` PK, `shed_name`, `opened_at`, `server_state`, `charging_resumed_at`, `ack_by`, `ack_at`, `resolved_at`, `local_ack_state` (`NONE`/`PENDING_UPLOAD`/`SENT`), `last_attempt_number`, `updated_seq`.
`seen_attempts`: `attempt_id` PK, `received_at` (pruned after 30 days).
`response_outbox`: `client_action_id` PK, `incident_id`, `type`, `device_time`, `upload_state`.

Past incidents are always readable offline. A **new** incident can't appear until it reaches AWS and is delivered by push or sync.

### 6.2 Dashboard
Offline banner ("You are offline. Past alerts are shown. New alerts cannot reach you."), last sync time, shed-phone last-heard time, sections **New (needs response)** and **Responded**, per-response **Sent ✓ / Waiting to send ⏳**.

### 6.3 Push handling and alarm suppression
For each data push (`incidentId`, `attemptId`, `attemptType`, `attemptNumber`, `stepIndex`, `shedName`, `occurredAt`):
1. Role ≠ Caretaker → ignore.
2. `attemptId` already in `seen_attempts` → ignore (duplicate delivery).
3. Incident known locally as acknowledged (`local_ack_state` ≠ `NONE`, or server `ackAt`/`resolvedAt` present) → **update silently, no sound**. This covers late scheduled pushes and pushes sent in the claim/ack millisecond window.
4. Otherwise → store, post on the alert channel (sound/vibration per preference) with `tag = incidentId` so each incident shows one notification. A legitimate reminder re-alerts.

`INCIDENT_UPDATE` silent data pushes (normal priority) are sent to every notified caretaker when an incident is acknowledged or resolved. They clear the notification on other phones; it's an optimisation, and sync is the source of truth.

### 6.4 Responses (offline-capable)
Buttons: **Acknowledge**, **Going to the shed**, **Charging/power is back** (caretaker-reported, not verified), **Need help**, **Resolve**.
Tap → Room transaction (outbox row + `local_ack_state = PENDING_UPLOAD`) → cancel the notification → `ResponseUploadWorker` (network constraint, backoff) → API with `clientActionId`. Rule 3 above stops further sound immediately, even before upload. If the server answers "already acknowledged by X", the local state adopts the server's `ackBy`/`ackAt`.

### 6.5 Notification preferences
Default sound / bundled custom sound, vibration on/off. SMS and email are shown as "Not available in this version". Channel sound and vibration are immutable after creation, so each combination is its own channel ID; on change, create the new channel, delete the old one, read back the effective settings (the user can still edit them in system settings), and `PATCH` the preferences to the server for display. The server never controls the sound.

### 6.6 Setup
Language → role → pairing code + name → notification permission → sound preference → **large "Send test alert" button** → checklist (volume, DND, OPPO notification/auto-launch settings).

---

## 7. Android permissions
Only declare what our code needs; **verify the merged manifest** (Android Studio → Merged Manifest, or `app/build/intermediates/merged_manifest/`) at M1 and M3, and record every permission libraries add.

| Permission | Declared by | Role | Why |
|---|---|---|---|
| `INTERNET`, `ACCESS_NETWORK_STATE` | app | both | API, offline banners |
| `POST_NOTIFICATIONS` | app | both | Runtime on 13+: shed status notification; caretaker alerts |
| `FOREGROUND_SERVICE`, `FOREGROUND_SERVICE_SPECIAL_USE` | app | shed | Monitoring service |
| `RECEIVE_BOOT_COMPLETED` | app | shed | Restart monitoring after reboot/update |
| `REQUEST_IGNORE_BATTERY_OPTIMIZATIONS` | app | shed | **Optional** checklist item only |
| `VIBRATE` | app, only if the implementation needs it | caretaker | Verify: notification-channel vibration may not need it; drop if unused |
| `WAKE_LOCK` | **not declared by us** | — | Expected to be merged in by WorkManager/FCM; recorded from the merged manifest |
| `com.google.android.c2dm.permission.RECEIVE` | FCM library | caretaker | Merged automatically |
| Deferred: `RECORD_AUDIO`, `SEND_SMS`, `USE_FULL_SCREEN_INTENT`, `SCHEDULE_EXACT_ALARM` | — | — | Not in MVP |

**Notification permission denied:**
- *Shed:* monitoring may keep running, but the status notification is hidden. Clear warning card: "Notifications are off. Monitoring still records events, but you won't see its status in the notification bar." The button opens settings.
- *Caretaker:* red banner on every screen: "Alerts are OFF. You will not hear power alerts." The server is told `notificationsEnabled=false`, and the shed owner sees it in the caretaker list.

**Battery optimization:** optional, never a forced pop-up. A checklist item explains the benefit and offers Allow / Skip. If skipped, the status shows "Reduced reliability: alerts may be delayed while on battery."

---

## 8. Data model (DynamoDB, on-demand)

### 8.1 Tables

| Table | PK / SK | Indexes / TTL | Attributes |
|---|---|---|---|
| `Sheds` | `shedId` | — | `farmName`, `shedName`, `ownerUserId`, `activeShedDeviceId`, `alertPolicy` {`ackTimeoutMin`, `repeatIntervalMin`, `maxAttempts`, `stopEscalationOnChargingResumed`}, `syncSeq` (Number), `version` (Number), `activeCodes` (≤ 3 `{code, expiresAtEpoch}`), `lastHeartbeatAt`, `monitoringState`, `openIncidentId` |
| `SetupIdempotency` | `setupKey` (`sha256(Idempotency-Key)`) | TTL `expiresAtEpoch` (90 days, so late replays after 24 h never re-create sheds) | `farmId`, `shedId`, `userId`, `deviceId`, `ownerCredentialId`, `recoverySecretHash`, `recoveryExpiresAtEpoch` (+24 h), `recoverySuccessCount` (max 5), `failedRecoveryAttempts` (max 5 lockout), `createdAt` *(zero plaintext tokens)* |
| `Users` | `userId` | GSI `shedId-index` | `shedId`, `name`, `role` (SHED_OWNER/CARETAKER), `caretakerRank` (PRIMARY/BACKUP), `backupOrder`, `language`, `notificationPrefs`, `notificationsEnabled` |
| `Devices` | `deviceId` | GSIs `currentTokenHash-index`, `previousTokenHash-index` | `userId`, `shedId`, `role` (`SHED_DEVICE`/`CARETAKER`), `currentTokenHash`, `tokenExpiresAt`, `previousTokenHash`, `previousTokenValidUntil`, `tokenVersion` (Number), `refreshTokenHash`, `refreshExpiresAt`, `previousRefreshTokenHash`, `revokedAt`, `revokedReason`, `fcmToken`, `fcmTokenInvalidAt`, `lastSeenAt`, `appVersion` |
| `OwnerSessions` | `ownerCredentialId` | GSIs `currentTokenHash-index`, `previousTokenHash-index` | `ownerUserId`, `shedId`, `role` (`SHED_OWNER`), `currentTokenHash`, `tokenExpiresAt` (+7 d), `previousTokenHash`, `previousTokenValidUntil`, `tokenVersion` (Number), `refreshTokenHash`, `refreshExpiresAt`, `previousRefreshTokenHash`, `revokedAt`, `revokedReason`, `lastUsedAt`, `createdAt` |
| `PairingCodes` | `code` | TTL `expiresAtEpoch` (15 min) | `shedId`, `rank`, `backupOrder`, `expiresAtEpoch` (checked explicitly on read), `createdByUserId`, `usedAt`, `usedByUserId` |
| `RateLimits` | `key` (e.g. `join#ip#<hash>`) | TTL `expiresAtEpoch` | `count`, `windowStart` |
| `Events` | `eventId` | GSI `incidentId-index` | `shedId`, `incidentId`, `type`, device timing fields (`occurredAt` for chronology), `receivedAt` (server audit time) |
| `Incidents` | `incidentId` | GSI `shedId-openedAt-index`; sparse GSI `alertPending-index` (`alertPending` present **only** in `ALERT_PENDING`, never `AWAITING_INTERRUPTION`); sparse GSI `stepDue-index` (PK `dueBucket`="DUE", SK `nextStepDueAt`, present only while a step is pending) | Bounded fields only: `shedId`, `shedName` (frozen), `state`, `placeholder` (BOOL), `version`, `openedAt`, `chargingResumedAt`, `resumedEventId`, `interruptionEventId`, `ackAt`, `ackBy`, `ackActionType`, `resolvedAt`, `resolvedBy`, `alertPlan` (frozen at creation, ≤ ~2 KB), `nextStepIndex`, `nextStepDueAt`, `planExhaustedAt`, `lastAttemptOutcome`, `acceptedCount`, `failedCount`, `syncSeq`, `updatedAt`. **Stream: NEW_IMAGE** |
| `NotificationAttempts` | PK `incidentId`, SK `attemptId` | TTL `expiresAtEpoch` (180 days); GSI `caretakerId-createdAt-index` | `attemptId`, `incidentId`, `caretakerId`, `deviceId`, `attemptType` (INITIAL / ESCALATION / REPEAT / RETRY / RESUMED_INFO / INCIDENT_UPDATE / TEST), `attemptNumber`, `stepIndex`, `retryOf`, `status` (SCHEDULED → SENT / FAILED / SKIPPED), `fcmMessageId`, `createdAt`, `sentAt`, `error` {`code`, `retryable`, `message`} |
| `ResponseActions` | PK `incidentId`, SK `clientActionId` | — | `type` (ACKNOWLEDGE / GOING / POWER_BACK_REPORTED / NEED_HELP / RESOLVE), `byUserId`, `deviceTime`, `serverTime`, `effective` (whether it was the acknowledging action) |
| `ShedChanges` | PK `shedId`, SK `seq` (Number) | TTL `expiresAtEpoch` (30 days) | `incidentId`, `changeType` (CREATED / STATE / ACK / RESOLVED / CHARGING_RESUMED / ACTION), `snapshot` (bounded incident summary), `at` |

Nothing that grows per incident lives inside the incident item.

### 8.2 Idempotency keys
| Write | Key | Mechanism |
|---|---|---|
| Setup shed | `Idempotency-Key` + `recoverySecret` | `SetupIdempotency` `attribute_not_exists(setupKey)`; valid recovery atomically rotates both `Devices` and `OwnerSessions` + increments `recoverySuccessCount` (max 5 in 24 h), failing safely if either is revoked |
| Token refresh | single-use `refreshTokenHash` | Independent conditional `UpdateItem` on `Devices` (device/caretaker) or `OwnerSessions` (owner); a lost response is recovered with the pending credential |
| Event upload | `eventId` (device UUID) | `PutItem … attribute_not_exists(eventId)` permanently (never 10-min `ClientRequestToken` alone); duplicate → `duplicate` result |
| Incident creation | `incidentId` (device UUID) | Created only by the first event (`attribute_not_exists(incidentId)`); late interruption reconciles `AWAITING_INTERRUPTION` placeholder |
| Notification send | `attemptId` = `{incidentId}#s{stepIndex}#{caretakerId}#r{retryNo}` (deterministic) | `PutItem … attribute_not_exists(attemptId)` before calling FCM |
| Scheduled step | Schedule name `{incidentId}-s{k}` | `ConflictException` on create = already scheduled = success |
| Response action | `clientActionId` (device UUID) | `PutItem … attribute_not_exists(clientActionId)` |
| Step execution | `nextStepIndex = :k` | Conditional claim (§9.4) |

### 8.3 Change log for sync (gap-free cursor)
Every incident mutation runs as one `TransactWriteItems`:
1. `Sheds` update: `SET syncSeq = :n1 CONDITION syncSeq = :n` (`:n` read just before);
2. `Incidents` update with its own business condition (claim, ack, …), `SET syncSeq = :n1`;
3. `ShedChanges` put `{shedId, seq: :n1, snapshot}`.

A conflict on step 1 means another writer advanced the counter: re-read and retry (bounded, jittered). Because seq *n+1* can only commit after seq *n* is visible, and `ShedChanges` is read with **strongly consistent** base-table queries (no GSI), a reader never sees a later sequence while an earlier one is missing. The cursor is the last applied `seq`, opaque to the client (HMAC-SHA256 signed). Changes expire after **30 days** (`expiresAtEpoch`); cursor expiry is enforced by retained sequence history (missing `cursor.seq + 1` **or** `firstItem.expiresAtEpoch <= nowEpoch`, independent of async DynamoDB TTL deletion timing), returning `410 CURSOR_EXPIRED` so the client performs a full resync (API_SPEC §5).

`updatedAt` is kept for display only and is never used as a sync cursor.

---

## 9. Alerting and escalation

### 9.1 Alert plan
At incident creation the api Lambda reads the shed's policy and caretakers and freezes an `alertPlan` into the incident: ordered steps `{stepIndex, offsetMin, attemptType, caretakerIds[]}` plus `stopEscalationOnChargingResumed`. Caretakers who join later aren't added to that plan (they see the incident in history). Revoked devices are skipped at send time.

### 9.2 Policy: sequential escalation, then repeats
| Setting | Default | Meaning |
|---|---|---|
| `ackTimeoutMin` | **5** | Wait at each escalation level before notifying the next caretaker |
| `repeatIntervalMin` | **5** | Gap between repeat rounds after the escalation ladder ends |
| `maxAttempts` | **3** | Number of repeat rounds; then the server stops sending |
| `stopEscalationOnChargingResumed` | **false** | When true, charging resumed stops further escalation and repeats |

1. **Ladder:** Primary → Backup 1 → Backup 2 → … (by `backupOrder`), one level every `ackTimeoutMin`. Each level alerts only that caretaker.
2. **Repeats:** `ackTimeoutMin` after the last level with no acknowledgement, send a repeat to everyone notified so far, every `repeatIntervalMin`, `maxAttempts` times.
3. **Exhausted:** set `planExhaustedAt`; the state is unchanged and the incident stays open on every phone with "No response after all reminders".

The ladder (`ackTimeoutMin`) and repeats (`repeatIntervalMin`, `maxAttempts`) are configured independently.

| Caretakers | Sends at minute (defaults) |
|---|---|
| Primary only | 0 P · 5 P · 10 P · 15 P → stop |
| Primary + B1 | 0 P · 5 B1 · 10 P+B1 · 15 P+B1 · 20 P+B1 → stop |
| Primary + B1 + B2 | 0 P · 5 B1 · 10 B2 · 15 all · 20 all · 25 all → stop |

### 9.3 Charging restoration
- Shed sends `CHARGING_RESUMED` → incident gets `chargingResumedAt` (an attribute, never a state).
- One `RESUMED_INFO` push goes to caretakers already notified: localized "Charging resumed at 10:51. Please still check the shed." It uses the info channel (no alarm sound).
- **The incident is never auto-resolved.** Electricity returning doesn't prove the birds are safe or that heating equipment works. A caretaker or the shed owner resolves explicitly.
- Escalation and repeats **continue** until someone acknowledges, unless the farmer enabled `stopEscalationOnChargingResumed`.

### 9.4 Race-safe claim before every send
Every send, whether stream-triggered step 0, a scheduled step *k*, or a reconciler retry, runs `runStep(incidentId, k)`:

1. **Claim the step** (in the §8.3 transaction):
   ```
   Incidents: SET nextStepIndex = :k+1, nextStepDueAt = :due(k+1) | REMOVE, version = version + 1, syncSeq = :n1
              REMOVE alertPending
   CONDITION  nextStepIndex = :k
          AND attribute_not_exists(ackAt)
          AND attribute_not_exists(resolvedAt)
          [AND attribute_not_exists(chargingResumedAt)   -- only if plan.stopEscalationOnChargingResumed]
   ```
   Condition fails → the step already ran, or the incident is acknowledged/resolved → **send nothing, exit**.
2. **Claim recipients:** for each caretaker in the step, `PutItem NotificationAttempts` with `status=SCHEDULED`, `attribute_not_exists(attemptId)`. Already exists with `SENT` → skip (duplicate invocation).
3. **Send** FCM (data, high priority, TTL 1 h). Then update the attempt to `SENT` + `fcmMessageId`, or `FAILED` + `error{code, retryable}`. Invalid token → mark `Devices.fcmTokenInvalidAt`, attempt `FAILED` (not retryable).
4. **Update incident outcome** (§10 transitions) with condition `attribute_not_exists(ackAt) AND attribute_not_exists(resolvedAt)`. If acked in the meantime, the update is skipped: the ack has already set the final state.
5. **Schedule step k+1** if it exists: one-time schedule `{incidentId}-s{k+1}` at `openedAt + offset`, `ActionAfterCompletion=DELETE`. `ConflictException` counts as success.

**Acknowledgement** (any response action, or resolve) is the mirror conditional write on the same item:
```
SET ackAt = :now, ackBy = :user, ackActionType = :t, state = ACKNOWLEDGED, version = version + 1, syncSeq = :n1
REMOVE nextStepDueAt
CONDITION attribute_not_exists(ackAt) AND attribute_not_exists(resolvedAt)
```
DynamoDB serializes the two writes on one item:
- **Ack first:** every later claim fails, and no further scheduled notification is sent.
- **Claim first:** that send was due before the ack. The ack still succeeds, and the next claim fails.

Then the ack handler deletes the pending schedule (best effort; correctness doesn't depend on it) and sends `INCIDENT_UPDATE` silent pushes.

**The residual window, stated honestly:** a push claimed milliseconds before an ack may still be delivered. The caretaker app's rule 3 (§6.3) suppresses its sound if it already knows of the ack, and the attempt is recorded as sent before the ack.

**Crash between claim and send:** the attempt stays `SCHEDULED` with no `fcmMessageId`. The reconciler re-invokes the step's recipients after 60 s using a `RETRY` attempt (`retryNo + 1`), subject to the same no-ack condition. Delivery is at-least-once per recipient per step. Duplicates are collapsed on the phone by `attemptId`/`incidentId`.

### 9.5 Stream processing and failure recovery
DynamoDB Streams deliver at least once and retain records for 24 h. `notifier` handles only `INSERT` for `ALERT_PENDING` incidents (`AWAITING_INTERRUPTION` placeholders are skipped and never alerted/escalated) and only calls `runStep(id, 0)`, so duplicates are no-ops. Partial-batch failures return `{ batchItemFailures: [{ itemIdentifier: record.eventID }] }`.

| Event-source mapping setting | Value |
|---|---|
| Filter | `eventName = INSERT` |
| `StartingPosition` | `TRIM_HORIZON` |
| `BatchSize` / `ParallelizationFactor` | 10 / 1 |
| `FunctionResponseTypes` | `ReportBatchItemFailures` |
| `BisectBatchOnFunctionError` | true |
| `MaximumRetryAttempts` | 5 |
| `MaximumRecordAgeInSeconds` | 3600 |
| `DestinationConfig.OnFailure` | SQS `dekhbhaal-notifier-dlq` (14 days) |

**DLQ monitoring, inspection & recovery:** CloudWatch alarm `NotifierDLQDepth > 0` alerts on any failed stream batch; operators inspect failed SQS messages (checking `incidentId`, shard/sequence metadata, and failure context without logging secrets), fix root cause, and run deliberate replay (`scripts/redrive.ps1` invoking `alertTick` idempotently) while deleting SQS messages only on confirmed success.

**EventBridge Scheduler targets:** retry policy of 3 attempts with a 1 h maximum event age; DLQ `dekhbhaal-alerttick-dlq`.

**`reconciler`** (rate schedule every 2 min) is the safety net for anything the stream or scheduler lost:
| Finds | Via | Action |
|---|---|---|
| Incidents in `ALERT_PENDING` > 60 s old | `alertPending-index` | invoke `alertTick` → `runStep(id, 0)` |
| Steps overdue > 2 min | `stepDue-index` (`nextStepDueAt < now − 2 min`) | invoke `alertTick` → `runStep(id, nextStepIndex)` |
| Attempts `SCHEDULED` > 60 s, or `FAILED` + retryable, on an unacked incident (max 3 retries per recipient per step) | `NotificationAttempts` query per overdue/open incident | invoke `alertTick` with `retry` |

All of these are safe to repeat because of the claims. `scripts/redrive.ps1` replays DLQ messages through `alertTick`.

### 9.6 Escalation sequence

```mermaid
sequenceDiagram
  autonumber
  participant S as Shed phone
  participant API as api
  participant DB as DynamoDB (Incidents, ShedChanges, Attempts)
  participant N as notifier (stream)
  participant SCH as Scheduler
  participant T as alertTick
  participant P as Primary
  participant B1 as Backup 1
  participant B2 as Backup 2
  S->>S: unplug, 5 s debounce, save incident + event (Room)
  S->>API: POST /sheds/{id}/events/batch (when online, retried)
  API->>DB: Tx: create incident (ALERT_PENDING, plan frozen) + seq++ + change
  DB-->>N: stream INSERT (at least once)
  N->>DB: Tx claim step 0 (nextStepIndex=0, no ack) ✓
  N->>DB: attempt P#s0 SCHEDULED
  N->>P: FCM INITIAL
  N->>DB: attempt SENT; state ALERT_REQUESTED
  N->>SCH: create {id}-s1 at +5 min
  SCH->>T: step 1
  T->>DB: Tx claim step 1 ✓
  T->>B1: FCM ESCALATION
  T->>DB: state ESCALATED
  T->>SCH: create {id}-s2 at +10 min
  B1->>B1: tap Acknowledge (saved locally first)
  B1->>API: POST /incidents/{id}/acknowledge (clientActionId)
  API->>DB: Tx: set ackAt (cond: no ackAt) ✓ + seq++ + change
  API->>SCH: delete {id}-s2 (best effort)
  API-->>P: INCIDENT_UPDATE (silent)
  SCH->>T: step 2 (if it still fires)
  T->>DB: Tx claim step 2 ✗ (ackAt exists) → stop, B2 never alerted
  Note over P,B2: A late push that was already in flight is silenced on the phone (§6.3 rule 3)
```

---

## 10. Incident states

| State | Meaning |
|---|---|
| `AWAITING_INTERRUPTION` | Out-of-order `CHARGING_RESUMED` arrived before `POSSIBLE_POWER_INTERRUPTION` (`placeholder=true`, excluded from `alertPending-index`, `stepDue-index`, and escalation) |
| `ALERT_PENDING` | Incident saved in AWS; no notification requested yet |
| `ALERT_REQUESTED` | FCM accepted at least one notification; no backup notified successfully yet |
| `ALERT_FAILED` | No notification has been accepted by FCM so far |
| `ESCALATED` | FCM accepted at least one notification to a backup caretaker |
| `ACKNOWLEDGED` | A caretaker responded (first response action) |
| `RESOLVED` | Incident manually closed (terminal) |

Attributes, not states: `chargingResumedAt`, `planExhaustedAt`, `lastAttemptOutcome`, `placeholder`.

| From | To | Trigger | Guard |
|---|---|---|---|
| — | `AWAITING_INTERRUPTION` | Out-of-order `CHARGING_RESUMED` for an unknown `incidentId` | `attribute_not_exists(incidentId)` |
| — | `ALERT_PENDING` | First `POSSIBLE_POWER_INTERRUPTION` for a new `incidentId` | `attribute_not_exists(incidentId)` |
| `AWAITING_INTERRUPTION` | `ALERT_PENDING` | Late `POSSIBLE_POWER_INTERRUPTION` reconciles `openedAt` + `placeholder=false` (preserves `chargingResumedAt`) | `placeholder = true` and not acked/resolved |
| `ACKNOWLEDGED` / `RESOLVED` (`placeholder=true`) | (state unchanged) | Late `POSSIBLE_POWER_INTERRUPTION` reconciles `openedAt` + `placeholder=false` (never reopens `RESOLVED`) | `placeholder = true` |
| `ALERT_PENDING` | `ALERT_REQUESTED` | Step 0: ≥ 1 attempt accepted | not acked/resolved |
| `ALERT_PENDING` | `ALERT_FAILED` | Step 0: all attempts failed or skipped (no valid token, FCM error) | not acked/resolved |
| `ALERT_FAILED` | `ALERT_REQUESTED` | **Recovery:** a RETRY or REPEAT to the primary is accepted | not acked/resolved |
| `ALERT_FAILED` | `ESCALATED` | **Recovery:** an ESCALATION attempt to a backup is accepted | not acked/resolved |
| `ALERT_REQUESTED` | `ESCALATED` | An attempt to a backup is accepted | not acked/resolved |
| `ALERT_REQUESTED` / `ESCALATED` | (unchanged) | Later attempts fail | Never downgraded; failure recorded in `lastAttemptOutcome` and Attempts |
| `AWAITING_INTERRUPTION` / `ALERT_PENDING` / `ALERT_REQUESTED` / `ALERT_FAILED` / `ESCALATED` | `ACKNOWLEDGED` | First response action from a caretaker in the shed | `attribute_not_exists(ackAt)` |
| any non-terminal | `RESOLVED` | Resolve by a caretaker or the shed owner; also sets `ackAt` if missing | `attribute_not_exists(resolvedAt)` |
| `RESOLVED` | — | Terminal. A new interruption creates a new incident. | — |

```mermaid
stateDiagram-v2
  [*] --> AWAITING_INTERRUPTION: out-of-order CHARGING_RESUMED
  [*] --> ALERT_PENDING: POSSIBLE_POWER_INTERRUPTION
  AWAITING_INTERRUPTION --> ALERT_PENDING: late interruption reconciles openedAt
  AWAITING_INTERRUPTION --> ACKNOWLEDGED: response action
  AWAITING_INTERRUPTION --> RESOLVED: resolve
  ALERT_PENDING --> ALERT_REQUESTED: step 0 accepted
  ALERT_PENDING --> ALERT_FAILED: step 0 all failed
  ALERT_FAILED --> ALERT_REQUESTED: retry/repeat to primary accepted
  ALERT_FAILED --> ESCALATED: backup attempt accepted
  ALERT_REQUESTED --> ESCALATED: backup attempt accepted
  ALERT_PENDING --> ACKNOWLEDGED: response action
  ALERT_REQUESTED --> ACKNOWLEDGED: response action
  ALERT_FAILED --> ACKNOWLEDGED: response action
  ESCALATED --> ACKNOWLEDGED: response action
  ALERT_PENDING --> RESOLVED: resolve
  ALERT_REQUESTED --> RESOLVED: resolve
  ALERT_FAILED --> RESOLVED: resolve
  ESCALATED --> RESOLVED: resolve
  ACKNOWLEDGED --> RESOLVED: resolve
  RESOLVED --> [*]
  note right of ESCALATED
    chargingResumedAt and planExhaustedAt
    are attributes, never states.
    Charging resumed never resolves.
    Late interruption never reopens RESOLVED.
  end note
```

All state writes are conditional on the allowed "from" states, so an out-of-order or duplicate Lambda can never move an incident backwards.

---

## 11. Observability (CloudWatch)
- **Logs:** structured JSON, 30-day retention, one log group per function (created by SAM). A redacting logger strips `authorization`, `token`, `deviceToken`, `fcmToken`, `private_key`, pairing codes and phone numbers. Request bodies are never logged whole. API Gateway access logs use a custom format without headers.
- **Custom metrics (Embedded Metric Format):** `AlertsAccepted`, `AlertsFailed`, `ClaimRejected`, `ReconcilerRecovered`, `EventToFirstAlertMs`, `AckLatencyMs`.
- **Alarms** (SNS topic, optional email subscription):

| Alarm | Threshold |
|---|---|
| Notifier DLQ / alertTick DLQ depth | > 0 |
| Stream `IteratorAge` | > 60 s for 5 min |
| Lambda `Errors` (any function) | > 0 in 5 min |
| Lambda `Throttles` | > 0 |
| API Gateway 5xx rate | > 2 % over 5 min |
| `AlertsFailed` | ≥ 3 in 10 min |
| `ReconcilerRecovered` | > 0 (means something was lost and recovered) |

- A small CloudWatch dashboard with these widgets is used during the demo.

---

## 12. Security

### 12.1 Tokens
- 32-byte random bearer tokens; only SHA-256 hashes (`currentTokenHash` / `previousTokenHash`) are stored on the server.
- **Physical separation (`Devices` vs `OwnerSessions`):**
  - `Devices` (`SHED_DEVICE` / `CARETAKER`): **30-day lifetime**, proactive refresh when `< 7 days` remain.
  - `OwnerSessions` (`SHED_OWNER`): **7-day lifetime**, proactive refresh when `< 2 days` remain, **completely isolated** from `Devices` (owner refresh never mutates `Devices` hashes, `tokenVersion`, or grace deadlines).
- **Refresh credential:** a separate single-use `<credentialId>.<secret>` per record (90 d device/caretaker, 30 d owner). `Devices` and `OwnerSessions` hold `refreshTokenHash`, `refreshExpiresAt` and `previousRefreshTokenHash` (reuse logging only). Protocol in API_SPEC §4.3.
- **Revocation overrides both tokens:** `DELETE /devices/{deviceId}` / owner revocation sets `revokedAt` and removes tokens, taking effect immediately in DB (within the 60 s authorizer cache TTL). Outbox `PENDING` events on Android are **never discarded** on token expiry or revocation.
- **Client secure storage:** ordinary farm/shed settings remain in Preferences DataStore (`SettingsStore`); `deviceToken`, `ownerToken`, and temporary `recoverySecret` both refresh credentials (and any pending next one) live in an `AndroidKeyStore`-backed `SecureCredentialStore`. Setup `recoverySecret` is erased only after **both** credentials and metadata persist durably. On Keystore corruption/invalidation, local Room outbox/incidents are preserved untouched and the user is shown the cloud access problem.

> **Unresolved:** an existing shed cannot regain cloud access if its refresh credential expires, is revoked or is lost with Keystore data. There is no recovery route until its API and security design are approved.

### 12.2 Pairing codes
- 6 digits, **single use** (`attribute_not_exists(usedAt)` conditional), 15 min TTL, at most 3 active codes per shed.
- **Brute-force protection:** API Gateway route throttle on `/caretakers/join` (rate 2/s, burst 5), plus `RateLimits`: max 5 failed attempts per source IP (hashed) per 15 min and 50 failed attempts globally per 15 min → `429` with `Retry-After`. With ≤ 3 valid codes among 10⁶, the chance of guessing a code within limits is negligible.
- Codes are never logged in full.

### 12.3 Device revocation
- Triggered by `DELETE /devices/{deviceId}` (self, or the shed owner for a caretaker) or by removing a caretaker.
- Server: sets `revokedAt`, clears `fcmToken`, and removes the caretaker from **future** plans. Open incidents' frozen plans skip revoked devices at send time (attempt `SKIPPED`, `error.code=DEVICE_REVOKED`).
- The authorizer cache is 60 s, so revocation takes effect within 60 s.
- App on `401 TOKEN_REVOKED`: stop upload/sync workers, keep local history read-only, show "This phone was removed from the shed. Join again." The shed phone keeps detecting and storing locally (I1, I4).

### 12.4 Authorization
The Lambda authorizer resolves `tokenScope` (`SHED_OWNER` / `SHED_DEVICE` / `CARETAKER`), `deviceId` (or `ownerCredentialId`), `userId`, `userRole`, `deviceRole` and `shedId` across `Devices` (`currentTokenHash-index` / `previousTokenHash-index`) and `OwnerSessions` (`currentTokenHash-index` / `previousTokenHash-index`). Each route checks both role/scope and shed membership (matrix in API_SPEC §6): `SHED_OWNER` (`OwnerSessions`) controls pairing/policy/caretakers, `SHED_DEVICE` (`Devices`, `deviceId === Sheds.activeShedDeviceId`) uploads shed events/heartbeats, caretakers cannot upload events or create pairing codes, and nobody can access another shed.

### 12.5 Secrets & transport security
- The FCM private key lives only in SSM SecureString and is read only by `notifier` and `alertTick`.
- AWS credentials live only on the deployer's machine (IAM Identity Center/SSO preferred).
- Nothing secret goes in the app or git. `google-services.json` is git-ignored with a template.
- **HTTPS transport rules:** release builds use a fixed HTTPS production endpoint (`usesCleartextTraffic="false"`, never permitting cleartext HTTP); debug builds may configure local/staging HTTPS endpoints for development.

---

## 13. IAM permission matrix
One execution role per function. Every function role also has `logs:CreateLogStream` + `logs:PutLogEvents` on **its own** pre-created log group only. Resources are table/index/queue/parameter ARNs, never `*`.

| Resource → / Role ↓ | Sheds | Users | Devices | OwnerSessions | PairingCodes / RateLimits | Events | Incidents (+GSIs) | NotificationAttempts | ResponseActions | ShedChanges | Other |
|---|---|---|---|---|---|---|---|---|---|---|---|
| `authorizer` | — | — | GetItem, Query (`currentTokenHash-index`, `previousTokenHash-index`) | GetItem, Query (`currentTokenHash-index`, `previousTokenHash-index`) | — | — | — | — | — | — | — |
| `api` | GetItem, UpdateItem (Tx) | GetItem, PutItem, UpdateItem, Query | GetItem, PutItem, UpdateItem | GetItem, PutItem, UpdateItem | GetItem, BatchGetItem, PutItem, UpdateItem | PutItem, Query | GetItem, PutItem, UpdateItem (Tx), Query | Query (read history) | PutItem, Query | PutItem (Tx), Query | `SetupIdempotency` GetItem, PutItem, UpdateItem (Tx); `scheduler:DeleteSchedule` (group `dekhbhaal-alerts`); `lambda:InvokeFunction` on `alertTick` (test alerts, INCIDENT_UPDATE fan-out). **No FCM key.** |
| `notifier` | UpdateItem (Tx seq) | — | GetItem, UpdateItem (`fcmTokenInvalidAt`) | — | — | — | UpdateItem (Tx) | PutItem, UpdateItem | — | PutItem (Tx) | Stream read on `Incidents` stream; `sqs:SendMessage` notifier DLQ; `scheduler:CreateSchedule` (group); `iam:PassRole` scheduler-invoke role; `ssm:GetParameter` FCM param; `kms:Decrypt` via SSM |
| `alertTick` | UpdateItem (Tx seq) | — | GetItem, UpdateItem (`fcmTokenInvalidAt`) | — | — | — | GetItem, UpdateItem (Tx) | GetItem, PutItem, UpdateItem, Query | — | PutItem (Tx) | `scheduler:CreateSchedule` (group); `iam:PassRole` scheduler-invoke role; `ssm:GetParameter` FCM param; `kms:Decrypt` via SSM. **No stream, no DLQ, no delete** |
| `reconciler` | — | — | — | — | — | — | Query (`alertPending-index`, `stepDue-index`) | Query | — | — | `lambda:InvokeFunction` on `alertTick` only. **No writes, no FCM key** |
| Scheduler invoke role | — | — | — | — | — | — | — | — | — | — | `lambda:InvokeFunction` on `alertTick`, `reconciler`; `sqs:SendMessage` alertTick DLQ |
| Deployer identity | CloudFormation, Lambda, API Gateway, DynamoDB, Scheduler, SQS, SNS, CloudWatch, IAM role creation scoped to `dekhbhaal-*`, SAM artifact bucket. Used only from the developer machine. |

`notifier` and `alertTick` differ: only `notifier` reads the stream and writes to the notifier DLQ; only `alertTick` loads incidents by ID and queries attempts for retries. `api` and `reconciler` never hold the FCM key.

---

## 14. Localization
- Every screen in `values/` + `values-hi/`. Lint `HardcodedText` = error. Unit tests check key parity and format-argument parity.
- Language saved in DataStore, applied immediately (`AppCompatDelegate.setApplicationLocales`), synced to `PATCH /users/me/preferences`, and restored on re-join.
- Push payloads carry **codes**, not prose:
  ```json
  { "type": "POSSIBLE_POWER_INTERRUPTION", "shedName": "Shed 1", "incidentId": "i-123",
    "attemptId": "i-123#s0#u-9#r0", "attemptType": "INITIAL", "attemptNumber": 1,
    "occurredAt": "2026-12-18T10:42:07+05:30" }
  ```
  Rendered on the phone. English: "Charging stopped — possible power interruption." Hindi: "चार्जिंग बंद हो गई है — बिजली जाने की आशंका है।" (`shedName` is user data, shown as entered.)
- **Test:** change the language while an incident is open → the incident screen, dashboard and the next notification render in the new language (stored data is codes, so nothing is re-fetched).
- Hindi verified on both physical phones at the largest font and display size, and reviewed by a native speaker.
- Voice isn't added for Hindi; voice input is outside MVP.

---

## 15. Scope
**MVP:** everything above.
**Outside MVP:** SMS, email, voice input, cloud speech, temperature sensors and temperature entry, Cognito, Bluetooth/local alert path, QR pairing, full-screen intents, direct-boot-aware monitoring, multiple farms UI, Play Store release, iOS, web dashboard.
**Stretch (only if P0/P1 are done):** on-device read-aloud of setup prompts, low-battery-while-unplugged event.
Anything not available is labelled "Not available in this version" wherever it would appear.

---

## 16. Known limitations (shown in app help and docs)
1. Charging loss may come from the cable, adapter, outlet or connector, not only mains. **The cause is never confirmed.**
2. While the shed phone has no connectivity, **no remote alert is possible**; caretakers can't see events that exist only on the shed phone.
3. Force-stop, crash, shutdown, battery depletion, OEM battery management, or a Task Manager stop can halt monitoring. After a reboot, monitoring resumes only after the phone is unlocked. "Monitoring unavailable" appears only after heartbeats stop, and heartbeat timing is best-effort.
4. FCM accepted ≠ delivered ≠ heard. Volume, DND, channel settings and OPPO/Motorola background rules affect delivery and sound.
5. Device clocks can be wrong; both device and server times are stored and shown.
6. Monitoring and alert delivery are **not guaranteed** when Android or network restrictions prevent them.
7. A caretaker phone that is switched off, has no network, has notifications disabled, or has force-stopped the app may not receive an alert promptly. The backend retries and escalates, but **cannot guarantee delivery**. The app never claims a caretaker has been alerted just because a push was requested.

---

## 17. Remaining open items
| # | Item | Default |
|---|---|---|
| R1 | Installed Android versions on the Moto and the OPPO | Check in Settings → About phone before M3 |
| R6 | Repeat rounds go to everyone notified so far | Yes |
| R7 | Caretakers added during an open incident | Not added to its frozen plan; they see it in history |
| R8 | Shed phone secure lock screen (direct boot) | Recommend none on the dedicated shed phone; otherwise unlock after every reboot |
