import { GetCommand, QueryCommand, TransactWriteCommand, type DynamoDBDocumentClient } from '@aws-sdk/lib-dynamodb';
import type { APIGatewayProxyEventV2, APIGatewayProxyStructuredResultV2 } from 'aws-lambda';
import { requireShedDevice, type AuthContext } from '../lib/authz';
import type { BackendConfig } from '../lib/config';
import { SHED_CHANGES_RETENTION_SECONDS } from '../lib/cursor';
import { ApiError, jsonResponse } from '../lib/errors';
import { cancellationReasonsOf, runTransactionWithRetry } from '../lib/txn';
import {
  ALLOWED_EVENT_TYPES,
  ALLOWED_PLUG_TYPES,
  MAX_BATCH_EVENTS,
  parseJsonBody,
} from '../lib/validation';

export interface EventsDeps {
  doc: DynamoDBDocumentClient;
  config: BackendConfig;
  nowMs?: () => number;
}

interface ShedRow {
  shedId: string;
  shedName: string;
  activeShedDeviceId?: string;
  syncSeq: number;
  alertPolicy: {
    ackTimeoutMin: number;
    repeatIntervalMin: number;
    maxAttempts: number;
    stopEscalationOnChargingResumed: boolean;
  };
}

interface UserRow {
  userId: string;
  role: string;
  caretakerRank?: 'PRIMARY' | 'BACKUP';
  backupOrder?: number;
}

interface IncidentRow {
  incidentId: string;
  shedId: string;
  shedName: string;
  state: string;
  placeholder?: boolean;
  version: number;
  openedAt: string;
  chargingResumedAt?: string;
  ackAt?: string;
  ackBy?: unknown;
  resolvedAt?: string;
  planExhaustedAt?: string;
  lastAttemptOutcome?: string;
  syncSeq: number;
}

interface ParsedEvent {
  eventId: string;
  incidentId?: string;
  type: string;
  occurredAt: string;
  elapsedRealtimeMs?: number;
  bootCount?: number;
  batteryPct?: number;
  plugTypeBefore?: string;
  detectedLate?: boolean;
}

function buildFrozenAlertPlan(shed: ShedRow, users: UserRow[]) {
  const policy = shed.alertPolicy ?? {
    ackTimeoutMin: 5,
    repeatIntervalMin: 5,
    maxAttempts: 3,
    stopEscalationOnChargingResumed: false,
  };
  const caretakers = users.filter((u) => u.role === 'CARETAKER');
  const primaries = caretakers.filter((u) => u.caretakerRank === 'PRIMARY').map((u) => u.userId);
  const backups = caretakers
    .filter((u) => u.caretakerRank === 'BACKUP')
    .sort((a, b) => (a.backupOrder ?? 99) - (b.backupOrder ?? 99))
    .map((u) => u.userId);

  const ladder = [...(primaries.length > 0 ? [primaries] : []), ...backups.map((id) => [id])];
  const steps: Array<{ stepIndex: number; offsetMin: number; attemptType: string; caretakerIds: string[] }> = [];
  const notifiedSoFar: string[] = [];

  ladder.forEach((group, idx) => {
    notifiedSoFar.push(...group);
    steps.push({
      stepIndex: idx,
      offsetMin: idx * policy.ackTimeoutMin,
      attemptType: idx === 0 ? 'INITIAL' : 'ESCALATION',
      caretakerIds: group,
    });
  });

  if (notifiedSoFar.length > 0) {
    const firstRepeatOffset = ladder.length * policy.ackTimeoutMin;
    for (let r = 0; r < policy.maxAttempts; r++) {
      steps.push({
        stepIndex: steps.length,
        offsetMin: firstRepeatOffset + r * policy.repeatIntervalMin,
        attemptType: 'REPEAT',
        caretakerIds: [...notifiedSoFar],
      });
    }
  }

  return {
    stopEscalationOnChargingResumed: policy.stopEscalationOnChargingResumed,
    steps,
  };
}

function validateRawEvent(raw: unknown): { ok: true; value: ParsedEvent } | { ok: false; eventId?: string; message: string } {
  if (typeof raw !== 'object' || raw === null || Array.isArray(raw)) {
    return { ok: false, message: 'Event entry must be an object.' };
  }
  const obj = raw as Record<string, unknown>;
  const eventId = typeof obj.eventId === 'string' && obj.eventId.trim() ? obj.eventId.trim() : undefined;
  if (!eventId || eventId.length > 128) {
    return { ok: false, eventId, message: 'eventId must be a non-empty string.' };
  }
  const type = typeof obj.type === 'string' ? obj.type : '';
  if (!ALLOWED_EVENT_TYPES.has(type)) {
    return { ok: false, eventId, message: `Unsupported event type '${type}'.` };
  }
  const occurredAt = typeof obj.occurredAt === 'string' ? obj.occurredAt.trim() : '';
  if (!occurredAt || Number.isNaN(Date.parse(occurredAt))) {
    return { ok: false, eventId, message: 'occurredAt must be a valid ISO-8601 timestamp.' };
  }
  const needsIncident = type === 'POSSIBLE_POWER_INTERRUPTION' || type === 'CHARGING_RESUMED';
  const incidentId = typeof obj.incidentId === 'string' && obj.incidentId.trim() ? obj.incidentId.trim() : undefined;
  if (needsIncident && !incidentId) {
    return { ok: false, eventId, message: `incidentId is required for ${type}.` };
  }
  if (obj.plugTypeBefore !== undefined && (typeof obj.plugTypeBefore !== 'string' || !ALLOWED_PLUG_TYPES.has(obj.plugTypeBefore))) {
    return { ok: false, eventId, message: 'Invalid plugTypeBefore.' };
  }
  return {
    ok: true,
    value: {
      eventId,
      incidentId,
      type,
      occurredAt,
      elapsedRealtimeMs: typeof obj.elapsedRealtimeMs === 'number' ? obj.elapsedRealtimeMs : undefined,
      bootCount: typeof obj.bootCount === 'number' ? obj.bootCount : undefined,
      batteryPct: typeof obj.batteryPct === 'number' ? obj.batteryPct : undefined,
      plugTypeBefore: typeof obj.plugTypeBefore === 'string' ? obj.plugTypeBefore : undefined,
      detectedLate: typeof obj.detectedLate === 'boolean' ? obj.detectedLate : false,
    },
  };
}

export function summarizeIncident(inc: IncidentRow) {
  return {
    incidentId: inc.incidentId,
    state: inc.state,
    placeholder: Boolean(inc.placeholder),
    openedAt: inc.openedAt,
    shedName: inc.shedName,
    chargingResumedAt: inc.chargingResumedAt ?? null,
    ackAt: inc.ackAt ?? null,
    ackBy: inc.ackBy ?? null,
    resolvedAt: inc.resolvedAt ?? null,
    planExhaustedAt: inc.planExhaustedAt ?? null,
    lastAttemptOutcome: inc.lastAttemptOutcome ?? null,
  };
}

export async function handleEventsBatch(
  event: APIGatewayProxyEventV2,
  shedId: string,
  auth: AuthContext,
  requestId: string,
  deps: EventsDeps,
): Promise<APIGatewayProxyStructuredResultV2> {
  const body = parseJsonBody(event);
  if (!Array.isArray(body.events) || body.events.length === 0 || body.events.length > MAX_BATCH_EVENTS) {
    throw new ApiError(400, 'VALIDATION_FAILED', `events must be an array of 1..${MAX_BATCH_EVENTS} items.`, false, {
      field: 'events',
    });
  }

  const shedRes = await deps.doc.send(new GetCommand({ TableName: deps.config.shedsTable, Key: { shedId } }));
  const initialShed = shedRes.Item as ShedRow | undefined;
  if (!initialShed) {
    throw new ApiError(404, 'NOT_FOUND', 'Shed not found.');
  }
  requireShedDevice(auth, shedId, initialShed.activeShedDeviceId);

  const usersRes = await deps.doc.send(
    new QueryCommand({
      TableName: deps.config.usersTable,
      IndexName: 'shedId-index',
      KeyConditionExpression: 'shedId = :s',
      ExpressionAttributeValues: { ':s': shedId },
    }),
  );
  const shedUsers = (usersRes.Items ?? []) as UserRow[];

  const resultsByIndex = new Array<Record<string, unknown>>(body.events.length);
  const validEntries: Array<{ idx: number; ev: ParsedEvent }> = [];

  body.events.forEach((raw, idx) => {
    const parsed = validateRawEvent(raw);
    if (!parsed.ok) {
      resultsByIndex[idx] = {
        eventId: parsed.eventId ?? null,
        status: 'rejected',
        error: { code: 'VALIDATION_FAILED', message: parsed.message, retryable: false },
      };
    } else {
      validEntries.push({ idx, ev: parsed.value });
    }
  });

  // Sort chronologically by device occurrence time while preserving original index for response ordering.
  validEntries.sort((a, b) => Date.parse(a.ev.occurredAt) - Date.parse(b.ev.occurredAt));

  for (const { idx, ev } of validEntries) {
    const nowMs = (deps.nowMs ?? Date.now)();
    const nowEpoch = Math.floor(nowMs / 1000);
    const receivedAt = new Date(nowMs).toISOString();
    const changeExpiresAt = nowEpoch + SHED_CHANGES_RETENTION_SECONDS;

    resultsByIndex[idx] = await processSingleEvent(
      ev,
      shedId,
      shedUsers,
      receivedAt,
      changeExpiresAt,
      deps,
    );
  }

  return jsonResponse(200, { results: resultsByIndex }, requestId);
}

async function processSingleEvent(
  ev: ParsedEvent,
  shedId: string,
  shedUsers: UserRow[],
  receivedAt: string,
  changeExpiresAt: number,
  deps: EventsDeps,
): Promise<Record<string, unknown>> {
  try {
    return await runTransactionWithRetry(
      async () => {
        const shedRes = await deps.doc.send(new GetCommand({ TableName: deps.config.shedsTable, Key: { shedId } }));
        const shed = shedRes.Item as ShedRow | undefined;
        if (!shed) throw new ApiError(404, 'NOT_FOUND', 'Shed not found.');

        const nextSeq = shed.syncSeq + 1;
        const eventItem = {
          eventId: ev.eventId,
          shedId,
          ...(ev.incidentId ? { incidentId: ev.incidentId } : {}),
          type: ev.type,
          occurredAt: ev.occurredAt,
          ...(ev.elapsedRealtimeMs !== undefined ? { elapsedRealtimeMs: ev.elapsedRealtimeMs } : {}),
          ...(ev.bootCount !== undefined ? { bootCount: ev.bootCount } : {}),
          ...(ev.batteryPct !== undefined ? { batteryPct: ev.batteryPct } : {}),
          ...(ev.plugTypeBefore !== undefined ? { plugTypeBefore: ev.plugTypeBefore } : {}),
          detectedLate: Boolean(ev.detectedLate),
          receivedAt,
        };

        if (ev.type === 'MONITORING_STARTED' || ev.type === 'MONITORING_STOPPED') {
          const monitoringState = ev.type === 'MONITORING_STARTED' ? 'MONITORING' : 'STOPPED';
          await deps.doc.send(
            new TransactWriteCommand({
              TransactItems: [
                {
                  Update: {
                    TableName: deps.config.shedsTable,
                    Key: { shedId },
                    UpdateExpression: 'SET syncSeq = :n1, monitoringState = :ms',
                    ConditionExpression: 'syncSeq = :n',
                    ExpressionAttributeValues: { ':n1': nextSeq, ':n': shed.syncSeq, ':ms': monitoringState },
                  },
                },
                {
                  Put: {
                    TableName: deps.config.eventsTable,
                    Item: eventItem,
                    ConditionExpression: 'attribute_not_exists(eventId)',
                  },
                },
              ],
            }),
          );
          return { eventId: ev.eventId, status: 'accepted' };
        }

        const incidentId = ev.incidentId!;
        const existingInc = (
          await deps.doc.send(new GetCommand({ TableName: deps.config.incidentsTable, Key: { incidentId } }))
        ).Item as IncidentRow | undefined;

        if (existingInc && existingInc.shedId !== shedId) {
          return {
            eventId: ev.eventId,
            status: 'rejected',
            error: { code: 'NOT_A_MEMBER', message: 'Incident belongs to another shed.', retryable: false },
          };
        }

        if (ev.type === 'POSSIBLE_POWER_INTERRUPTION') {
          if (!existingInc) {
            const alertPlan = buildFrozenAlertPlan(shed, shedUsers);
            const newIncident: IncidentRow & Record<string, unknown> = {
              incidentId,
              shedId,
              shedName: shed.shedName,
              state: 'ALERT_PENDING',
              placeholder: false,
              alertPending: 'PENDING',
              version: 1,
              openedAt: ev.occurredAt,
              interruptionEventId: ev.eventId,
              alertPlan,
              nextStepIndex: 0,
              syncSeq: nextSeq,
              updatedAt: receivedAt,
            };
            await deps.doc.send(
              new TransactWriteCommand({
                TransactItems: [
                  {
                    Update: {
                      TableName: deps.config.shedsTable,
                      Key: { shedId },
                      UpdateExpression: 'SET syncSeq = :n1, openIncidentId = :inc',
                      ConditionExpression: 'syncSeq = :n',
                      ExpressionAttributeValues: { ':n1': nextSeq, ':n': shed.syncSeq, ':inc': incidentId },
                    },
                  },
                  {
                    Put: {
                      TableName: deps.config.eventsTable,
                      Item: eventItem,
                      ConditionExpression: 'attribute_not_exists(eventId)',
                    },
                  },
                  {
                    Put: {
                      TableName: deps.config.incidentsTable,
                      Item: newIncident,
                      ConditionExpression: 'attribute_not_exists(incidentId)',
                    },
                  },
                  {
                    Put: {
                      TableName: deps.config.shedChangesTable,
                      Item: {
                        shedId,
                        seq: nextSeq,
                        incidentId,
                        changeType: 'CREATED',
                        snapshot: summarizeIncident(newIncident),
                        at: receivedAt,
                        expiresAtEpoch: changeExpiresAt,
                      },
                      ConditionExpression: 'attribute_not_exists(seq)',
                    },
                  },
                ],
              }),
            );
            return { eventId: ev.eventId, status: 'accepted', incident: { incidentId, state: 'ALERT_PENDING' } };
          }

          if (existingInc.placeholder) {
            const promoteFromPlaceholder = existingInc.state === 'AWAITING_INTERRUPTION';
            const nextState = promoteFromPlaceholder ? 'ALERT_PENDING' : existingInc.state;
            const reconciledSummary: IncidentRow = {
              ...existingInc,
              openedAt: ev.occurredAt,
              placeholder: false,
              state: nextState,
              syncSeq: nextSeq,
            };
            const updateExpr = promoteFromPlaceholder
              ? 'SET openedAt = :openedAt, placeholder = :f, interruptionEventId = :evId, #st = :alertPending, alertPending = :apVal, syncSeq = :n1, version = version + :one, updatedAt = :now'
              : 'SET openedAt = :openedAt, placeholder = :f, interruptionEventId = :evId, syncSeq = :n1, version = version + :one, updatedAt = :now';

            await deps.doc.send(
              new TransactWriteCommand({
                TransactItems: [
                  {
                    Update: {
                      TableName: deps.config.shedsTable,
                      Key: { shedId },
                      UpdateExpression: 'SET syncSeq = :n1',
                      ConditionExpression: 'syncSeq = :n',
                      ExpressionAttributeValues: { ':n1': nextSeq, ':n': shed.syncSeq },
                    },
                  },
                  {
                    Put: {
                      TableName: deps.config.eventsTable,
                      Item: eventItem,
                      ConditionExpression: 'attribute_not_exists(eventId)',
                    },
                  },
                  {
                    Update: {
                      TableName: deps.config.incidentsTable,
                      Key: { incidentId },
                      UpdateExpression: updateExpr,
                      ConditionExpression: 'attribute_exists(incidentId) AND placeholder = :t AND version = :ver',
                      ...(promoteFromPlaceholder ? { ExpressionAttributeNames: { '#st': 'state' } } : {}),
                      ExpressionAttributeValues: {
                        ':openedAt': ev.occurredAt,
                        ':f': false,
                        ':t': true,
                        ':evId': ev.eventId,
                        ':n1': nextSeq,
                        ':one': 1,
                        ':now': receivedAt,
                        ':ver': existingInc.version,
                        ...(promoteFromPlaceholder ? { ':alertPending': 'ALERT_PENDING', ':apVal': 'PENDING' } : {}),
                      },
                    },
                  },
                  {
                    Put: {
                      TableName: deps.config.shedChangesTable,
                      Item: {
                        shedId,
                        seq: nextSeq,
                        incidentId,
                        changeType: 'STATE',
                        snapshot: summarizeIncident(reconciledSummary),
                        at: receivedAt,
                        expiresAtEpoch: changeExpiresAt,
                      },
                      ConditionExpression: 'attribute_not_exists(seq)',
                    },
                  },
                ],
              }),
            );
            return { eventId: ev.eventId, status: 'accepted', incident: { incidentId, state: nextState } };
          }

          // Existing non-placeholder incident: check whether this eventId is an idempotent duplicate.
          const existingEv = await deps.doc.send(
            new GetCommand({ TableName: deps.config.eventsTable, Key: { eventId: ev.eventId } }),
          );
          if (existingEv.Item) {
            return {
              eventId: ev.eventId,
              status: 'duplicate',
              incident: { incidentId, state: existingInc.state },
            };
          }
          return {
            eventId: ev.eventId,
            status: 'rejected',
            error: {
              code: 'VALIDATION_FAILED',
              message: 'Incident already opened by a different interruption event.',
              retryable: false,
            },
          };
        }

        // ev.type === 'CHARGING_RESUMED'
        if (!existingInc) {
          // Out-of-order CHARGING_RESUMED before POSSIBLE_POWER_INTERRUPTION → AWAITING_INTERRUPTION placeholder.
          const alertPlan = buildFrozenAlertPlan(shed, shedUsers);
          const placeholderInc: IncidentRow & Record<string, unknown> = {
            incidentId,
            shedId,
            shedName: shed.shedName,
            state: 'AWAITING_INTERRUPTION',
            placeholder: true,
            // alertPending intentionally omitted so placeholder is excluded from alertPending-index & escalation.
            version: 1,
            openedAt: ev.occurredAt,
            chargingResumedAt: ev.occurredAt,
            resumedEventId: ev.eventId,
            alertPlan,
            nextStepIndex: 0,
            syncSeq: nextSeq,
            updatedAt: receivedAt,
          };
          await deps.doc.send(
            new TransactWriteCommand({
              TransactItems: [
                {
                  Update: {
                    TableName: deps.config.shedsTable,
                    Key: { shedId },
                    UpdateExpression: 'SET syncSeq = :n1',
                    ConditionExpression: 'syncSeq = :n',
                    ExpressionAttributeValues: { ':n1': nextSeq, ':n': shed.syncSeq },
                  },
                },
                {
                  Put: {
                    TableName: deps.config.eventsTable,
                    Item: eventItem,
                    ConditionExpression: 'attribute_not_exists(eventId)',
                  },
                },
                {
                  Put: {
                    TableName: deps.config.incidentsTable,
                    Item: placeholderInc,
                    ConditionExpression: 'attribute_not_exists(incidentId)',
                  },
                },
                {
                  Put: {
                    TableName: deps.config.shedChangesTable,
                    Item: {
                      shedId,
                      seq: nextSeq,
                      incidentId,
                      changeType: 'CHARGING_RESUMED',
                      snapshot: summarizeIncident(placeholderInc),
                      at: receivedAt,
                      expiresAtEpoch: changeExpiresAt,
                    },
                    ConditionExpression: 'attribute_not_exists(seq)',
                  },
                },
              ],
            }),
          );
          return { eventId: ev.eventId, status: 'accepted', incident: { incidentId, state: 'AWAITING_INTERRUPTION' } };
        }

        // Normal or duplicate CHARGING_RESUMED on existing incident: preserve earliest chargingResumedAt, never resolve.
        const earliestResumed =
          existingInc.chargingResumedAt && Date.parse(existingInc.chargingResumedAt) <= Date.parse(ev.occurredAt)
            ? existingInc.chargingResumedAt
            : ev.occurredAt;
        const updatedSummary: IncidentRow = {
          ...existingInc,
          chargingResumedAt: earliestResumed,
          syncSeq: nextSeq,
        };
        await deps.doc.send(
          new TransactWriteCommand({
            TransactItems: [
              {
                Update: {
                  TableName: deps.config.shedsTable,
                  Key: { shedId },
                  UpdateExpression: 'SET syncSeq = :n1',
                  ConditionExpression: 'syncSeq = :n',
                  ExpressionAttributeValues: { ':n1': nextSeq, ':n': shed.syncSeq },
                },
              },
              {
                Put: {
                  TableName: deps.config.eventsTable,
                  Item: eventItem,
                  ConditionExpression: 'attribute_not_exists(eventId)',
                },
              },
              {
                Update: {
                  TableName: deps.config.incidentsTable,
                  Key: { incidentId },
                  UpdateExpression:
                    'SET chargingResumedAt = :cr, resumedEventId = if_not_exists(resumedEventId, :evId), syncSeq = :n1, version = version + :one, updatedAt = :now',
                  ConditionExpression: 'attribute_exists(incidentId) AND version = :ver',
                  ExpressionAttributeValues: {
                    ':cr': earliestResumed,
                    ':evId': ev.eventId,
                    ':n1': nextSeq,
                    ':one': 1,
                    ':now': receivedAt,
                    ':ver': existingInc.version,
                  },
                },
              },
              {
                Put: {
                  TableName: deps.config.shedChangesTable,
                  Item: {
                    shedId,
                    seq: nextSeq,
                    incidentId,
                    changeType: 'CHARGING_RESUMED',
                    snapshot: summarizeIncident(updatedSummary),
                    at: receivedAt,
                    expiresAtEpoch: changeExpiresAt,
                  },
                  ConditionExpression: 'attribute_not_exists(seq)',
                },
              },
            ],
          }),
        );
        return { eventId: ev.eventId, status: 'accepted', incident: { incidentId, state: existingInc.state } };
      },
      {
        // Only retry when Sheds.syncSeq (index 0) or Incidents.version conflicted while Events.eventId (index 1) did NOT fail.
        isRetryableCancel: (reasons) => {
          if (reasons[1]?.Code === 'ConditionalCheckFailed') return false;
          return reasons[0]?.Code === 'ConditionalCheckFailed' || reasons[2]?.Code === 'ConditionalCheckFailed';
        },
      },
    );
  } catch (err) {
    const reasons = cancellationReasonsOf(err);
    if (reasons && reasons[1]?.Code === 'ConditionalCheckFailed' && ev.incidentId) {
      const inc = (
        await deps.doc.send(new GetCommand({ TableName: deps.config.incidentsTable, Key: { incidentId: ev.incidentId } }))
      ).Item as IncidentRow | undefined;
      return {
        eventId: ev.eventId,
        status: 'duplicate',
        ...(inc ? { incident: { incidentId: inc.incidentId, state: inc.state } } : {}),
      };
    }
    if (reasons && reasons[1]?.Code === 'ConditionalCheckFailed') {
      return { eventId: ev.eventId, status: 'duplicate' };
    }
    throw err;
  }
}
