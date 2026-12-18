# DekhBhaal — API Specification (Proposed, rev 3)

> Status: **PROPOSAL — awaiting approval.** Companion to [ARCHITECTURE.md](ARCHITECTURE.md).
> Base URL: API Gateway HTTP API in `ap-south-1`, prefix `/v1`. JSON over HTTPS only. Times are ISO-8601 with offset. IDs are opaque strings.

---

## 1. Conventions
- **Auth:** `Authorization: Bearer <deviceToken>` on all routes except `POST /setup/shed` and `POST /caretakers/join`.
- **Request ID:** every response includes the `x-request-id` header; error bodies repeat it.
- **Idempotency:** writes from phones carry client-generated IDs (`eventId`, `incidentId`, `clientActionId`). Retrying with the same ID returns the original outcome, never a duplicate. Natural-key-less creates (`setup/shed`, `caretakers/join`, `pairing-code`) are *not* idempotent; see the retry rules in §4.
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
| 401 | `TOKEN_EXPIRED` | no | Expired → re-join (refresh isn't possible after expiry) |
| 401 | `TOKEN_ROTATED` | no | Old token used after the grace period → use the newest token; if none, re-join |
| 401 | `TOKEN_REVOKED` | no | Device removed → stop workers, keep local data read-only, show re-join screen |
| 403 | `FORBIDDEN_ROLE` | no | Wrong role for this route (e.g. shed device acknowledging) |
| 403 | `NOT_A_MEMBER` | no | Resource belongs to another shed |
| 404 | `NOT_FOUND` | no | Unknown shed/incident/device |
| 409 | `PAIRING_CODE_USED` | no | Ask the owner for a new code |
| 409 | `INCIDENT_RESOLVED` | no | Action on a resolved incident: local state adopts `RESOLVED` |
| 409 | `CONFLICT` | yes (once) | Concurrent update lost after server retries; retry once |
| 410 | `PAIRING_CODE_EXPIRED` | no | Ask for a new code |
| 410 | `CURSOR_EXPIRED` | no | Full resync (§5.2) |
| 413 | `PAYLOAD_TOO_LARGE` | no | Split the batch |
| 429 | `RATE_LIMITED` | yes | Wait for `Retry-After` |
| 500 | `INTERNAL` | yes | Backoff |
| 502/503/504 | `DEPENDENCY_UNAVAILABLE` / gateway errors | yes | Backoff |

An acknowledgement on an already-acknowledged incident is **not an error**: it returns `200` with the existing `ackBy`/`ackAt` and `"effective": false`.

---

## 3. Endpoints

Roles: **SO** = shed owner's shed device, **CT** = caretaker device of the same shed (**P** primary / **B** backup), **any** = any authenticated member of the shed, **none** = unauthenticated.

| # | Method & path | Roles | Purpose |
|---|---|---|---|
| 1 | `POST /setup/shed` | none | Create farm, shed, owner user and shed device; returns `deviceToken` |
| 2 | `POST /sheds/{shedId}/pairing-code` | SO | Create a single-use code for rank PRIMARY/BACKUP(+order) |
| 3 | `POST /caretakers/join` | none (rate-limited) | Redeem a code; create user + device; returns `deviceToken` |
| 4 | `GET /users/me` · `PATCH /users/me` | any | Profile (name) |
| 5 | `GET /users/me/preferences` · `PATCH /users/me/preferences` | any | Language and general preferences |
| 6 | `POST /devices/register-token` | CT | Register/replace the FCM token |
| 7 | `POST /devices/refresh` | any | Rotate the bearer token (§4.3) |
| 8 | `DELETE /devices/{deviceId}` | self, or SO for caretakers of the shed | Revoke a device |
| 9 | `PATCH /caretakers/{caretakerId}/preferences` | that CT | Notification preferences (sound/vibration; SMS/email rejected as `VALIDATION_FAILED` "not available") |
| 10 | `GET /sheds/{shedId}/caretakers` | any | List caretakers with rank, order, `notificationsEnabled` |
| 11 | `PATCH /sheds/{shedId}/caretakers/{caretakerId}` | SO | Change rank / backup order (affects future incidents only) |
| 12 | `GET /sheds/{shedId}/alert-policy` · `PATCH …` | any (read) · SO (write) | `ackTimeoutMin`, `repeatIntervalMin`, `maxAttempts`, `stopEscalationOnChargingResumed` |
| 13 | `POST /sheds/{shedId}/events/batch` | SO | Upload pending events (idempotent per `eventId`) |
| 14 | `POST /sheds/{shedId}/heartbeat` | SO | Liveness + monitoring state |
| 15 | `GET /sheds/{shedId}/status` | any | `lastHeartbeatAt`, `monitoringState`, open incident summary |
| 16 | `GET /sheds/{shedId}/sync` | any | Change-log sync (§5.1) |
| 17 | `GET /sheds/{shedId}/incidents` | any | History, paged (§5.3) |
| 18 | `GET /incidents/{incidentId}` | any | Detail + actions + attempts summary |
| 19 | `GET /incidents/{incidentId}/attempts` | any | Notification attempts, paged |
| 20 | `POST /incidents/{incidentId}/acknowledge` | CT | Idempotent acknowledgement |
| 21 | `POST /incidents/{incidentId}/actions` | CT | Response action; the first one also acknowledges |
| 22 | `POST /incidents/{incidentId}/resolve` | CT, SO | Close the incident (sets ack if missing) |
| 23 | `POST /sheds/{shedId}/test-alert` | any | Test push to one or all caretakers (no escalation, no incident) |

Out of MVP (return `404` until built): temperature, SMS/email channels.

### 3.1 Key payloads

**1. Setup shed**
```json
POST /v1/setup/shed
{ "farmName": "Sharma Farm", "shedName": "Shed 1", "ownerName": "Ramesh",
  "language": "hi", "appVersion": "0.1.0" }
→ 201 { "farmId": "f-…", "shedId": "s-…", "userId": "u-…", "deviceId": "d-…",
        "deviceToken": "…(shown once)…", "tokenExpiresAt": "…", "alertPolicy": { … } }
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
        "shedId": "s-1", "shedName": "Shed 1", "rank": "BACKUP", "backupOrder": 1 }
Errors: 404 NOT_FOUND (unknown code; counts toward rate limit), 409 PAIRING_CODE_USED,
        410 PAIRING_CODE_EXPIRED, 429 RATE_LIMITED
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
Per-event `status`: `accepted` | `duplicate` (already stored; treat as synced) | `rejected` (+ `error.code`; don't retry that event). The batch is `200` even when individual events are rejected. Allowed `type`s: `POSSIBLE_POWER_INTERRUPTION`, `CHARGING_RESUMED`, `MONITORING_STARTED`, `MONITORING_STOPPED`.

**20/21. Acknowledge / action**
```json
POST /v1/incidents/i-91ab/actions
{ "clientActionId": "a-55…", "type": "GOING", "deviceTime": "2026-12-18T10:47:30+05:30" }
→ 200 { "incidentId": "i-91ab", "state": "ACKNOWLEDGED", "ackBy": { "userId": "u-…", "name": "Suresh" },
        "ackAt": "…", "effective": true, "syncSeq": 128 }
```
`type`: `ACKNOWLEDGE`, `GOING`, `POWER_BACK_REPORTED`, `NEED_HELP` (resolve uses route 22). Retrying the same `clientActionId` returns the same body.

**14. Heartbeat**
```json
POST /v1/sheds/s-1/heartbeat
{ "monitoringState": "MONITORING", "charging": true, "batteryPct": 100,
  "pendingEvents": 0, "notificationsEnabled": true, "batteryOptimizationExempt": false,
  "deviceTime": "…" }
→ 204
```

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
| 409 `CONFLICT` | Retry once immediately |
| 401 `TOKEN_ROTATED` within grace | Use the newest stored token and retry once |
| 401 `TOKEN_EXPIRED` / `TOKEN_REVOKED` / `UNAUTHENTICATED` | Stop syncing; keep local data; re-join screen |
| 400, 403, 404, 410 (except `CURSOR_EXPIRED`), 413 | Don't retry the item: mark it `REJECTED` with the code; surface it in diagnostics |
| 410 `CURSOR_EXPIRED` | Full resync |
| Batch upload | Retries only the events not yet `accepted`/`duplicate` |

Ordering: the shed uploads the oldest events first. The server tolerates out-of-order `CHARGING_RESUMED`: if it arrives before the interruption event, a placeholder incident is created and marked resumed.

### 4.2 Non-idempotent creates
`setup/shed`, `caretakers/join` and `pairing-code` aren't safely retryable after a lost response, because tokens can't be re-issued from a hash. The app retries **only** when the request definitely didn't reach the server (connection failure before send). Otherwise it shows "Please check setup status and try again", and the owner issues a new code. This is acceptable for the demo; a stored idempotency key is a future improvement.

### 4.3 Token refresh and rotation
`POST /devices/refresh` → `200 { "deviceToken": "…new…", "tokenExpiresAt": "…" }`. The old token stays valid for 5 min (grace). A refresh retried with the old token during the grace period issues another new token and invalidates the previous new one, so the client always ends up with exactly one valid token. The client stores the new token before discarding the old.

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
- Cursor older than the 30-day change retention → `410 CURSOR_EXPIRED` → the client calls without a cursor and replaces its incident cache (local unsent responses are preserved and re-uploaded).

### 5.3 History lists
`GET /sheds/{shedId}/incidents?limit=20&pageToken=<opaque>` queries `shedId-openedAt-index` descending. `pageToken` wraps DynamoDB's `LastEvaluatedKey` (which includes the `incidentId` tiebreaker), so pages are stable even with equal `openedAt`. The token is opaque, validated for the caller's shed, and expires after 24 h. `GET /incidents/{id}/attempts` pages the same way on `attemptId`.

---

## 6. Authorization matrix (summary)
| Route group | SO (shed device) | CT primary | CT backup | Other shed | Revoked/expired |
|---|---|---|---|---|---|
| events/batch, heartbeat | ✅ | 403 | 403 | 403 | 401 |
| pairing-code, alert-policy PATCH, caretaker rank PATCH | ✅ | 403 | 403 | 403 | 401 |
| acknowledge, actions | 403 | ✅ | ✅ | 403 | 401 |
| resolve | ✅ | ✅ | ✅ | 403 | 401 |
| sync, incidents, status, caretakers list, test-alert | ✅ | ✅ | ✅ | 403 | 401 |
| register-token, caretaker preferences | 403 | ✅ (self) | ✅ (self) | 403 | 401 |
| devices DELETE | ✅ (self + caretakers) | ✅ (self) | ✅ (self) | 403 | 401 |

Each cell is covered by an automated test (IMPLEMENTATION_PLAN, P1-6).
