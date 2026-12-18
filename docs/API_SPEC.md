# DekhBhaal — API Specification (Proposed, rev 3)

> Status: **PROPOSAL — awaiting approval.** Companion to [ARCHITECTURE.md](ARCHITECTURE.md).
> Base URL: API Gateway HTTP API in `ap-south-1`, prefix `/v1`. JSON over HTTPS only. Times are ISO-8601 with offset. IDs are opaque strings.

---

## 1. Conventions
- **Auth:** `Authorization: Bearer <deviceToken>` on all routes except `POST /setup/shed` and `POST /caretakers/join`.
- **Request ID:** every response includes the `x-request-id` header; error bodies repeat it.
- **Idempotency:** writes from phones carry client-generated IDs (`eventId`, `incidentId`, `clientActionId`, `Idempotency-Key` on `setup/shed`). Retrying with the same ID returns the original outcome, never a duplicate. `pairing-code` and `caretakers/join` are not idempotent on retry after a lost response; see §4.2–4.3.
- **Versioning:** breaking changes go to `/v2`; new optional fields may appear at any time, and clients must ignore unknown fields.
- **Payload limits:** 64 KB per request; `events/batch` ≤ 50 events.

---

## 2. Error format

```json
HTTP/1.1 409 Conflict
Retry-After: (only on 429/503)
{
  "error": {
    "code": "PAIRING_CODE_USED",
    "message": "This pairing code has already been used.",
    "retryable": false,
    "requestId": "8b0e…",
    "details": { "field": "pairingCode" }
  }
}
```
`message` is English, for logs only. **Apps localize from `code`** and never show `message` to users.

| HTTP | `code` | Retryable | Client action |
|---|---|---|---|
| 400 | `VALIDATION_FAILED` | no | Bug or bad input: mark the outbox row `REJECTED`, log it |
| 401 | `UNAUTHENTICATED` | no | Missing/unknown token → re-setup/re-join |
| 401 | `TOKEN_EXPIRED` | no | Access token expired → refresh with the refresh credential (§4.3) |
| 401 | `REFRESH_TOKEN_INVALID` | no | Unknown or already used; after a lost response see §4.3, otherwise cloud access is lost |
| 401 | `REFRESH_TOKEN_EXPIRED` | no | Cloud access is lost (§4.3); keep local data |
| 401 | `TOKEN_ROTATED` | no | Old token used after the grace period → use the newest token; if none, re-join |
| 401 | `TOKEN_REVOKED` | no | Device removed → stop workers, keep local data read-only, show re-join screen |
| 403 | `FORBIDDEN_ROLE` | no | Wrong role for this route (e.g. shed device acknowledging) |
| 403 | `NOT_A_MEMBER` | no | Resource belongs to another shed |
| 404 | `NOT_FOUND` | no | Unknown shed/incident/device |
| 409 | `PAIRING_CODE_USED` | no | Ask the owner for a new code |
| 409 | `SETUP_ALREADY_COMPLETED` | no | Setup already exists for this key without valid recovery proof; re-run setup with a new key if needed |
| 409 | `INCIDENT_RESOLVED` | no | Action on a resolved incident: local state adopts `RESOLVED` |
| 409 | `CONFLICT` | yes (once) | Concurrent update lost after server retries; retry once |
| 410 | `PAIRING_CODE_EXPIRED` | no | Ask for a new code |
| 410 | `SETUP_RECOVERY_EXPIRED` | no | 24 h setup recovery window expired; start a fresh setup |
| 410 | `CURSOR_EXPIRED` | no | Full resync (§5.2) |
| 413 | `PAYLOAD_TOO_LARGE` | no | Split the batch |
| 429 | `RATE_LIMITED` | yes | Wait for `Retry-After` |
| 500 | `INTERNAL` | yes | Backoff |
| 502/503/504 | `DEPENDENCY_UNAVAILABLE` / gateway errors | yes | Backoff |

An acknowledgement on an already-acknowledged incident is **not an error**: it returns `200` with the existing `ackBy`/`ackAt` and `"effective": false`.

---

## 3. Endpoints

Roles: **SO** = `SHED_OWNER` (owner pairing/admin session authenticated via `OwnerSessions` `ownerToken`), **SD** = `SHED_DEVICE` (physical shed monitoring device authenticated via `Devices` `deviceToken`), **CT** = caretaker device (**P** primary / **B** backup), **any** = any authenticated member of the shed (`SO`, `SD`, or `CT`), **none** = unauthenticated. **SO** and **SD** are strictly separate credentials: `deviceToken` never holds owner privileges and `ownerToken` never holds shed-device upload privileges.

| # | Method & path | Roles | Purpose |
|---|---|---|---|
| 1 | `POST /setup/shed` | none | Idempotent setup (`Idempotency-Key` + `recoverySecret`); creates farm, shed, owner user (`SO`), owner session (`OwnerSessions`), and active shed device (`SD`); returns both `deviceToken` and `ownerToken` |
| 2 | `POST /sheds/{shedId}/pairing-code` | SO | Create a single-use code for rank PRIMARY/BACKUP(+order) |
| 3 | `POST /caretakers/join` | none (rate-limited) | Redeem a code; create user + device; returns `deviceToken` |
| 4 | `GET /users/me` · `PATCH /users/me` | any | Profile (name) |
| 5 | `GET /users/me/preferences` · `PATCH /users/me/preferences` | any | Language and general preferences |
| 6 | `POST /devices/register-token` | CT | Register/replace the FCM token |
| 7 | `POST /devices/refresh` | refresh credential | Single-use refresh-credential rotation (§4.3) for either device/caretaker (`Devices`) or owner session (`OwnerSessions`) independently |
| 8 | `DELETE /devices/{deviceId}` | self, or SO for caretakers of the shed | Revoke a device |
| 9 | `PATCH /caretakers/{caretakerId}/preferences` | that CT | Notification preferences (sound/vibration; SMS/email rejected as `VALIDATION_FAILED` "not available") |
| 10 | `GET /sheds/{shedId}/caretakers` | any | List caretakers with rank, order, `notificationsEnabled` |
| 11 | `PATCH /sheds/{shedId}/caretakers/{caretakerId}` | SO | Change rank / backup order (affects future incidents only) |
| 12 | `GET /sheds/{shedId}/alert-policy` · `PATCH …` | any (read) · SO (write) | `ackTimeoutMin`, `repeatIntervalMin`, `maxAttempts`, `stopEscalationOnChargingResumed` |
| 13 | `POST /sheds/{shedId}/events/batch` | SD | Upload pending events (permanent `eventId` idempotency) |
| 14 | `POST /sheds/{shedId}/heartbeat` | SD | Liveness + reported monitoring state (`MONITORING` / `STOPPED` / `UNAVAILABLE` / `NOT_STARTED`) |
| 15 | `GET /sheds/{shedId}/status` | any | `lastHeartbeatAt`, `heartbeatStatus` (`FRESH` / `STALE` / `NEVER`), reported `monitoringState`, open incident summary |
| 16 | `GET /sheds/{shedId}/sync` | any | Change-log sync (§5.1) |
| 17 | `GET /sheds/{shedId}/incidents` | any | History, paged (§5.3) |
| 18 | `GET /incidents/{incidentId}` | any | Detail + actions + attempts summary |
| 19 | `GET /incidents/{incidentId}/attempts` | any | Notification attempts, paged |
| 20 | `POST /incidents/{incidentId}/acknowledge` | CT | Idempotent acknowledgement |
| 21 | `POST /incidents/{incidentId}/actions` | CT | Response action; the first one also acknowledges |
| 22 | `POST /incidents/{incidentId}/resolve` | CT, SO/SD | Close the incident (sets ack if missing) |
| 23 | `POST /sheds/{shedId}/test-alert` | any | Test push to one or all caretakers (no escalation, no incident) |

Out of MVP (return `404` until built): temperature, SMS/email channels.

### 3.1 Key payloads

**1. Setup shed**
```json
POST /v1/setup/shed
Idempotency-Key: <client-uuid>
{ "farmName": "Sharma Farm", "shedName": "Shed 1", "ownerName": "Ramesh",
  "language": "hi", "appVersion": "0.1.0", "recoverySecret": "<32-byte-secret>" }
→ 201 (or 200 on valid recovery) {
  "farmId": "f-…", "shedId": "s-…", "userId": "u-…",
  "deviceId": "d-…", "deviceToken": "…(shown once)…", "tokenExpiresAt": "…(+30 d)",
  "ownerCredentialId": "o-…", "ownerToken": "…(shown once)…", "ownerTokenExpiresAt": "…(+7 d)",
  "deviceRefreshToken": "d-….…(shown once)…", "deviceRefreshExpiresAt": "…(+90 d)",
  "ownerRefreshToken": "o-….…(shown once)…", "ownerRefreshExpiresAt": "…(+30 d)",
  "alertPolicy": { … }
}
```

**2. Pairing code**
```json
POST /v1/sheds/s-1/pairing-code   { "rank": "BACKUP", "backupOrder": 1 }
→ 201 { "code": "482913", "expiresAt": "…+15 min", "rank": "BACKUP", "backupOrder": 1 }
```

**3. Join**
```json
POST /v1/caretakers/join
{ "pairingCode": "482913", "name": "Suresh", "language": "hi",
  "fcmToken": "…", "notificationsEnabled": true, "appVersion": "0.1.0" }
→ 201 { "caretakerId": "u-…", "deviceId": "d-…", "deviceToken": "…", "tokenExpiresAt": "…",
        "deviceRefreshToken": "d-….…", "deviceRefreshExpiresAt": "…(+90 d)",
        "shedId": "s-1", "shedName": "Shed 1", "rank": "BACKUP", "backupOrder": 1 }
Errors: 404 NOT_FOUND (unknown code; counts toward rate limit), 409 PAIRING_CODE_USED,
        410 PAIRING_CODE_EXPIRED, 429 RATE_LIMITED
```

**6. Register token** (caretaker phone only; the app does not call it until Firebase is configured)
```json
POST /v1/devices/register-token   { "fcmToken": "…" }
→ 200 { "registered": true }
```

**9. Caretaker preferences** (that caretaker only; all three fields required; `sms`/`email` → 400)
```json
PATCH /v1/caretakers/u-…/preferences   { "soundMode": "DEFAULT|CUSTOM", "vibration": true, "notificationsEnabled": true }
→ 200 { "notificationPrefs": { "soundMode": "CUSTOM", "vibration": true }, "notificationsEnabled": true }
```

**13. Events batch**
```json
POST /v1/sheds/s-1/events/batch
{ "events": [ {
    "eventId": "e-6f1c…", "incidentId": "i-91ab…", "type": "POSSIBLE_POWER_INTERRUPTION",
    "occurredAt": "2026-12-18T10:42:07.120+05:30", "elapsedRealtimeMs": 81234567,
    "bootCount": 41, "batteryPct": 87, "plugTypeBefore": "AC", "detectedLate": false } ] }
→ 200 { "results": [ { "eventId": "e-6f1c…", "status": "accepted",
                       "incident": { "incidentId": "i-91ab…", "state": "ALERT_PENDING" } } ] }
```
Per-event `status`: `accepted` | `duplicate` (already stored; treat as synced) | `rejected` (+ `error.code`; retain locally for diagnostics, don't retry). The batch is `200` when every event reaches `accepted`, `duplicate`, or `rejected`; transient `409 CONFLICT` / `503` halts uncommitted events so the client retries only uncommitted `PENDING` events. Allowed `type`s: `POSSIBLE_POWER_INTERRUPTION`, `CHARGING_RESUMED`, `MONITORING_STARTED`, `MONITORING_STOPPED`. Out-of-order `CHARGING_RESUMED` creates a placeholder incident in state `AWAITING_INTERRUPTION` (not alerted/escalated) until `POSSIBLE_POWER_INTERRUPTION` arrives.

**20/21. Acknowledge / action**
```json
POST /v1/incidents/i-91ab/actions
{ "clientActionId": "a-55…", "type": "GOING", "deviceTime": "2026-12-18T10:47:30+05:30" }
→ 200 { "incidentId": "i-91ab", "state": "ACKNOWLEDGED", "ackBy": { "userId": "u-…", "name": "Suresh" },
        "ackAt": "…", "effective": true, "syncSeq": 128 }
```
`type`: `ACKNOWLEDGE`, `GOING`, `POWER_BACK_REPORTED`, `NEED_HELP` (resolve uses route 22). Retrying the same `clientActionId` returns the same body.

**14. Heartbeat & 15. Status**
```json
POST /v1/sheds/s-1/heartbeat
{ "monitoringState": "MONITORING", "charging": true, "batteryPct": 100,
  "pendingEvents": 0, "notificationsEnabled": true, "batteryOptimizationExempt": false,
  "deviceTime": "…" }
→ 204
```
Accepted `monitoringState`: `"MONITORING"` | `"STOPPED"` | `"UNAVAILABLE"` | `"NOT_STARTED"`. Inactive shed devices (`deviceId != Sheds.activeShedDeviceId`) are rejected (`403 FORBIDDEN_ROLE`).

```json
GET /v1/sheds/s-1/status
→ 200 {
  "shedId": "s-1", "shedName": "Shed 1",
  "monitoringState": "MONITORING",
  "lastHeartbeatAt": "2026-12-18T10:30:00Z",
  "heartbeatStatus": "FRESH",
  "staleAfterMinutes": 45,
  "openIncident": { "incidentId": "i-…", "state": "ALERT_PENDING", "openedAt": "…" }
}
```
`heartbeatStatus` (`"FRESH"` | `"STALE"` | `"NEVER"`) is calculated server-side from `lastHeartbeatAt` (> 45 min → `"STALE"`) and **never overwrites** `monitoringState`. A `"FRESH"` heartbeat reflects recent network/WorkManager execution only, never proof that foreground charging detection is healthy.

**23. Test alert**
```json
POST /v1/sheds/s-1/test-alert   { "caretakerId": "u-…" }   // omit for all caretakers
→ 202 { "attempts": [ { "attemptId": "test-…#u-…", "status": "SCHEDULED" } ] }
```
The result is visible via `GET /incidents/{testId}/attempts`, and the app shows "Test sent to FCM" only after the attempt reaches `SENT`.

---

## 4. Retry rules

### 4.1 Client (Android, WorkManager)
| Situation | Behaviour |
|---|---|
| No network | Work waits on `NetworkType.CONNECTED`; the event stays `PENDING` and the offline banner shows |
| Timeout, DNS/TLS error, 500, 502, 503, 504 | Exponential backoff, 30 s initial, ×2, with WorkManager's jitter, capped by WorkManager (5 h). An immediate attempt also runs when connectivity returns |
| 429 | Wait at least `Retry-After`, then continue the backoff |
| 409 `CONFLICT` / 503 `DEPENDENCY_UNAVAILABLE` | Retry uncommitted `PENDING` events with backoff (committed events return `duplicate`) |
| Any 401 on a protected route | Refresh once (§4.3) and retry once. If the refresh fails for good: pause workers, preserve all local `PENDING` Room events/incidents intact, show the cloud access problem |
| 400, 403, 404, 410 (except `CURSOR_EXPIRED`), 413 | Don't retry the item: mark it `REJECTED` with the code; retain for diagnostics |
| 410 `CURSOR_EXPIRED` | Never mark pending outbox events `REJECTED` or discard them: trigger full `/sync` (without cursor) and preserve all `PENDING` outbox rows |
| Batch upload | `accepted`/`duplicate` → mark `SYNCED`; `rejected` → mark `REJECTED` (no infinite retry); `409`/`503`/timeout → retry uncommitted events with same `eventId`s |

Ordering: the shed uploads the oldest events first (`occurredAt` defines event chronology; server `receivedAt` is stored for audit). Out-of-order `CHARGING_RESUMED` before `POSSIBLE_POWER_INTERRUPTION` creates an `AWAITING_INTERRUPTION` placeholder incident (never auto-resolved or escalated), which reconciles when the interruption arrives without reverting any acknowledgement or resolution.

### 4.2 Setup idempotency and lost-response recovery
- Before sending `POST /v1/setup/shed`, the Android client persists `(Idempotency-Key, recoverySecret)` in Keystore-backed secure storage (`SecureCredentialStore`) and **erases `recoverySecret` only after** both `deviceToken` and `ownerToken` plus farm/shed metadata are durably persisted. If the app crashes after receiving the tokens but before saving them, relaunching retries with the stored `(Idempotency-Key, recoverySecret)`.
- Server stores `SetupIdempotency` (`setupKey = sha256(Idempotency-Key)`, `recoverySecretHash = sha256(recoverySecret)`, `ownerCredentialId`, `recoveryExpiresAtEpoch = +24 h`, retained 90 days so late replays never create duplicate sheds, **zero plaintext tokens**).
- Replays with `Idempotency-Key` alone (missing or mismatched `recoverySecret`) return `409 SETUP_ALREADY_COMPLETED` (locked after 5 failed secret checks via `failedRecoveryAttempts`).
- Valid recovery within 24 h (constant-time `recoverySecretHash` match, `recoverySuccessCount < 5`) atomically in **one `TransactWriteItems`** increments `recoverySuccessCount` and rotates **both** `Devices.currentTokenHash` and `OwnerSessions.currentTokenHash` only when **neither** is revoked; if either is revoked, the transaction rolls back with no partial rotation (`409 CONFLICT` / `401 TOKEN_REVOKED`). Past 24 h returns `410 SETUP_RECOVERY_EXPIRED`.
- `caretakers/join` and `pairing-code` remain non-idempotent on lost responses (retry only on pre-send connection failure).

### 4.3 Token refresh (refresh credential; device & owner sessions independent)
`POST /devices/refresh` `{ "refreshToken": "<credentialId>.<secret>", "nextRefreshTokenHash": "<sha256 hex of the next secret>" }`
- **No bearer auth.** The refresh credential alone authenticates. An access token, expired or not, cannot refresh.
- Response: device/caretaker `{ deviceToken, tokenExpiresAt, deviceRefreshExpiresAt }`; owner `{ ownerToken, ownerTokenExpiresAt, ownerRefreshExpiresAt }`.
- **Lifetimes:** access 30 d (device/caretaker) and 7 d (owner); refresh 90 d and 30 d, renewed on each rotation.
- **Single use:** the phone generates the next secret (32 random bytes), saves it in Keystore-backed storage and sends only its hash. The server swaps it in with one conditional update (hash matches, not revoked, not expired). Reuse is rejected and logged; it does not revoke the credential.
- **Lost response:** the phone retries with the credential it holds. On `REFRESH_TOKEN_INVALID` with a pending secret saved, the earlier rotation succeeded, so the pending secret is the current one and is used to rotate again. This produces one `refresh_token_reused` log entry.
- The replaced access token stays usable for 5 minutes (never past its own expiry) for requests in flight.
- **Revocation:** `revokedAt` on the record blocks both the access and the refresh credential (subject to the 60 s authorizer cache).

> **Unresolved:** an existing shed cannot regain cloud access if its refresh credential expires, is revoked or is lost with Keystore data. There is no recovery route until its API and security design are approved.

### 4.4 Server-side
- DynamoDB transaction conflicts (`TransactionCanceled` on `syncSeq`): up to 5 retries with jitter, then `409 CONFLICT`.
- FCM `UNAVAILABLE`/`INTERNAL`/quota errors: 2 in-Lambda retries (250 ms, 1 s). After that the attempt is `FAILED` with `retryable=true`, and the reconciler retries it (max 3 per recipient per step).
- FCM `UNREGISTERED`/`INVALID_ARGUMENT`: not retried; the device token is marked invalid, and the caretaker app re-registers on next open.
- Stream and Scheduler retries and DLQs: ARCHITECTURE §9.5.

---

## 5. Pagination and sync

### 5.1 `GET /sheds/{shedId}/sync?cursor=<opaque>&limit=100`
```json
→ 200 {
  "changes": [
    { "seq": 127, "incidentId": "i-91ab", "changeType": "STATE",
      "snapshot": { "state": "ESCALATED", "openedAt": "…", "shedName": "Shed 1",
                    "chargingResumedAt": null, "ackAt": null, "ackBy": null,
                    "resolvedAt": null, "planExhaustedAt": null, "lastAttemptOutcome": "SENT" } },
    { "seq": 128, "incidentId": "i-91ab", "changeType": "ACK", "snapshot": { … } } ],
  "nextCursor": "eyJ2IjoxLCJzZXEiOjEyOH0",
  "hasMore": false
}
```
- The cursor encodes `{v, shedId, seq}`, is opaque to clients, and is validated against the caller's shed.
- The server reads `ShedChanges` with a **strongly consistent** query `seq > cursor.seq`, ascending, up to `limit`. Because sequence numbers are allocated in the same transaction as the change (ARCHITECTURE §8.3), there are no gaps or reordering. A client that applies pages in order never misses a change, even when many changes share a timestamp.
- The client applies snapshots by `incidentId` (last write wins by `seq`) and stores `nextCursor` only **after** the page is committed to Room.
- `hasMore: true` → request again immediately with `nextCursor`.

### 5.2 First sync and resync
- No cursor → `200 { "snapshot": [ up to 50 most recent incidents ], "nextCursor": "<current syncSeq>", "hasMore": false }`.
- Cursor older than the 30-day retained sequence history (missing `cursor.seq + 1` **or** `firstItem.expiresAtEpoch <= nowEpoch`, independent of async DynamoDB TTL deletion timing) → `410 CURSOR_EXPIRED` → the client calls without a cursor and replaces its incident cache (local unsent responses are preserved and re-uploaded).

### 5.3 History lists
`GET /sheds/{shedId}/incidents?limit=20&pageToken=<opaque>` queries `shedId-openedAt-index` descending. `pageToken` wraps DynamoDB's `LastEvaluatedKey` (`{ v, shedId, lek, exp }`, 24 h TTL) **HMAC-SHA256 signed** and validated against the caller's shed, so pages are stable and tamper-resistant even with equal `openedAt`. `GET /incidents/{id}/attempts` pages the same way on `attemptId`.

---

## 6. Authorization matrix (summary)
| Route group | SO (`SHED_OWNER`) | SD (`SHED_DEVICE`) | CT primary | CT backup | Other shed | Revoked/expired |
|---|---|---|---|---|---|---|
| events/batch, heartbeat | 403 (if not SD) | ✅ | 403 | 403 | 403 | 401 |
| pairing-code, alert-policy PATCH, caretaker rank PATCH | ✅ | 403 (if not SO) | 403 | 403 | 403 | 401 |
| acknowledge, actions | 403 | 403 | ✅ | ✅ | 403 | 401 |
| resolve | ✅ | ✅ | ✅ | ✅ | 403 | 401 |
| sync, incidents, status, caretakers list, test-alert | ✅ | ✅ | ✅ | ✅ | 403 | 401 |
| register-token, caretaker preferences | 403 | 403 | ✅ (self) | ✅ (self) | 403 | 401 |
| devices DELETE | ✅ (self + caretakers) | ✅ (self) | ✅ (self) | ✅ (self) | 403 | 401 |

*(Note: `POST /setup/shed` issues two independent credentials: an owner session (`SO`, `OwnerSessions`) and an active shed device (`SD`, `Devices`). `SO` cannot upload shed events/heartbeats and `SD` cannot manage pairing/policy/caretakers.)*

Each cell is covered by an automated test (IMPLEMENTATION_PLAN, P1-6).
