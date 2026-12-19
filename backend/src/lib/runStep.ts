import {
  GetCommand,
  PutCommand,
  QueryCommand,
  TransactWriteCommand,
  UpdateCommand,
  type DynamoDBDocumentClient,
} from '@aws-sdk/lib-dynamodb';
import { summarizeIncident } from '../routes/events';
import type { StepScheduler } from './alertClients';
import type { BackendConfig } from './config';
import { SHED_CHANGES_RETENTION_SECONDS } from './cursor';
import { defaultLogger, type RedactingLogger } from './logger';
import type { PushResult, PushSender } from './push';
import { cancellationReasonsOf, runTransactionWithRetry } from './txn';

export interface AlertDeps {
  doc: DynamoDBDocumentClient;
  config: BackendConfig;
  sender: PushSender;
  scheduler: StepScheduler;
  logger?: RedactingLogger;
  nowMs?: () => number;
}

const ATTEMPT_RETENTION_SECONDS = 180 * 24 * 60 * 60;
/** A one-time schedule in the past would never fire. */
const MIN_SCHEDULE_DELAY_MS = 60_000;

interface PlanStep {
  stepIndex: number;
  offsetMin: number;
  attemptType: string;
  caretakerIds: string[];
}

interface Incident {
  incidentId: string;
  shedId: string;
  shedName: string;
  state: string;
  placeholder?: boolean;
  openedAt: string;
  ackAt?: string;
  resolvedAt?: string;
  chargingResumedAt?: string;
  nextStepIndex?: number;
  acceptedCount?: number;
  failedCount?: number;
  alertPlan?: { stopEscalationOnChargingResumed: boolean; steps: PlanStep[] };
  [key: string]: unknown;
}

export type StepResult = 'skipped' | 'sent' | 'failed';

export async function runStep(incidentId: string, stepIndex: number, deps: AlertDeps): Promise<StepResult> {
  const nowMs = (deps.nowMs ?? Date.now)();
  const incident = await claimStep(incidentId, stepIndex, nowMs, deps);
  if (!incident) return 'skipped';

  const steps = incident.alertPlan?.steps ?? [];
  const step = steps[stepIndex];
  let accepted = 0;
  let failed = 0;
  let backupAccepted = false;

  for (const caretakerId of step?.caretakerIds ?? []) {
    const attemptId = `${incidentId}#s${stepIndex}#${caretakerId}#r0`;
    const user = (
      await deps.doc.send(new GetCommand({ TableName: deps.config.usersTable, Key: { userId: caretakerId } }))
    ).Item;
    const created = await createAttempt(deps, nowMs, {
      incidentId,
      attemptId,
      caretakerId,
      deviceId: user?.deviceId,
      attemptType: step.attemptType,
      attemptNumber: stepIndex + 1,
      stepIndex,
    });
    if (!created) continue;

    const result = await sendToDevice(deps, user?.deviceId as string | undefined, {
      type: 'ALERT',
      incidentId,
      attemptId,
      attemptType: step.attemptType,
      attemptNumber: String(stepIndex + 1),
      stepIndex: String(stepIndex),
      shedName: incident.shedName,
      occurredAt: incident.openedAt,
    });
    await finishAttempt(deps, incidentId, attemptId, result);
    if (result.ok) {
      accepted++;
      if (user?.caretakerRank === 'BACKUP') backupAccepted = true;
    } else {
      failed++;
    }
  }

  await recordOutcome(incidentId, { accepted, failed, backupAccepted }, deps);

  const next = steps[stepIndex + 1];
  if (next) {
    const dueMs = Date.parse(incident.openedAt) + next.offsetMin * 60_000;
    try {
      await deps.scheduler.schedule(incidentId, next.stepIndex, Math.max(dueMs, nowMs + MIN_SCHEDULE_DELAY_MS));
    } catch (err) {
      // The step is already claimed, so throwing would not repeat it; the reconciler (P1-1) covers this.
      (deps.logger ?? defaultLogger).error('alert_schedule_failed', {
        incidentId,
        stepIndex: next.stepIndex,
        errorName: (err as Error)?.name,
      });
    }
  }
  return accepted > 0 ? 'sent' : 'failed';
}

export async function getIncident(incidentId: string, deps: AlertDeps): Promise<Incident | undefined> {
  const res = await deps.doc.send(
    new GetCommand({ TableName: deps.config.incidentsTable, Key: { incidentId }, ConsistentRead: true }),
  );
  return res.Item as Incident | undefined;
}

/** Writes the incident and a ShedChanges row in one transaction, under the shed's sequence number. */
export async function writeIncident(
  deps: AlertDeps,
  incident: Incident,
  changed: Record<string, unknown>,
  update: {
    UpdateExpression: string;
    ConditionExpression: string;
    ExpressionAttributeNames?: Record<string, string>;
    ExpressionAttributeValues: Record<string, unknown>;
  },
): Promise<void> {
  const nowMs = (deps.nowMs ?? Date.now)();
  const shed = (
    await deps.doc.send(
      new GetCommand({ TableName: deps.config.shedsTable, Key: { shedId: incident.shedId }, ConsistentRead: true }),
    )
  ).Item as { syncSeq: number };
  const seq = shed.syncSeq + 1;
  await deps.doc.send(
    new TransactWriteCommand({
      TransactItems: [
        {
          Update: {
            TableName: deps.config.shedsTable,
            Key: { shedId: incident.shedId },
            UpdateExpression: 'SET syncSeq = :n1',
            ConditionExpression: 'syncSeq = :n',
            ExpressionAttributeValues: { ':n1': seq, ':n': shed.syncSeq },
          },
        },
        {
          Update: {
            TableName: deps.config.incidentsTable,
            Key: { incidentId: incident.incidentId },
            ...update,
            ExpressionAttributeValues: { ...update.ExpressionAttributeValues, ':seq': seq },
          },
        },
        {
          Put: {
            TableName: deps.config.shedChangesTable,
            Item: {
              shedId: incident.shedId,
              seq,
              incidentId: incident.incidentId,
              changeType: 'UPDATED',
              snapshot: summarizeIncident({ ...incident, ...changed, syncSeq: seq } as never),
              at: new Date(nowMs).toISOString(),
              expiresAtEpoch: Math.floor(nowMs / 1000) + SHED_CHANGES_RETENTION_SECONDS,
            },
            ConditionExpression: 'attribute_not_exists(seq)',
          },
        },
      ],
    }),
  );
}

/** Only a failed shed sequence check is worth another try; a failed incident condition is final. */
export const sequenceRetry = {
  isRetryableCancel: (reasons: Array<{ Code?: string }>) =>
    reasons[0]?.Code === 'ConditionalCheckFailed' && reasons[1]?.Code !== 'ConditionalCheckFailed',
};

const NOT_CLOSED = 'attribute_not_exists(ackAt) AND attribute_not_exists(resolvedAt)';

async function claimStep(
  incidentId: string,
  stepIndex: number,
  nowMs: number,
  deps: AlertDeps,
): Promise<Incident | undefined> {
  try {
    return await runTransactionWithRetry(async () => {
      const incident = await getIncident(incidentId, deps);
      if (!incident || incident.placeholder || incident.state === 'AWAITING_INTERRUPTION') return undefined;
      if (incident.ackAt || incident.resolvedAt || (incident.nextStepIndex ?? 0) !== stepIndex) return undefined;
      const plan = incident.alertPlan;
      if (plan?.stopEscalationOnChargingResumed && incident.chargingResumedAt) return undefined;

      const next = plan?.steps[stepIndex + 1];
      const dueAt = next
        ? new Date(Date.parse(incident.openedAt) + next.offsetMin * 60_000).toISOString()
        : undefined;
      await writeIncident(deps, incident, { nextStepIndex: stepIndex + 1 }, {
        UpdateExpression: `SET nextStepIndex = :next, version = version + :one, syncSeq = :seq, updatedAt = :now${
          dueAt ? ', nextStepDueAt = :due, dueBucket = :bucket' : ', planExhaustedAt = :now'
        } REMOVE alertPending${dueAt ? '' : ', nextStepDueAt, dueBucket'}`,
        ConditionExpression:
          `nextStepIndex = :k AND ${NOT_CLOSED}` +
          (plan?.stopEscalationOnChargingResumed ? ' AND attribute_not_exists(chargingResumedAt)' : ''),
        ExpressionAttributeValues: {
          ':k': stepIndex,
          ':next': stepIndex + 1,
          ':one': 1,
          ':now': new Date(nowMs).toISOString(),
          ...(dueAt ? { ':due': dueAt, ':bucket': 'DUE' } : {}),
        },
      });
      return incident;
    }, sequenceRetry);
  } catch (err) {
    if (cancellationReasonsOf(err)?.[1]?.Code === 'ConditionalCheckFailed') return undefined;
    throw err;
  }
}

async function recordOutcome(
  incidentId: string,
  outcome: { accepted: number; failed: number; backupAccepted: boolean },
  deps: AlertDeps,
): Promise<void> {
  try {
    await runTransactionWithRetry(async () => {
      const incident = await getIncident(incidentId, deps);
      if (!incident || incident.ackAt || incident.resolvedAt) return;
      const acceptedCount = (incident.acceptedCount ?? 0) + outcome.accepted;
      const failedCount = (incident.failedCount ?? 0) + outcome.failed;
      let state = 'ALERT_FAILED';
      if (acceptedCount > 0) {
        state = outcome.backupAccepted || incident.state === 'ESCALATED' ? 'ESCALATED' : 'ALERT_REQUESTED';
      }
      const lastAttemptOutcome = outcome.accepted > 0 ? 'SENT' : 'FAILED';
      await writeIncident(deps, incident, { state, acceptedCount, failedCount }, {
        UpdateExpression:
          'SET #state = :state, acceptedCount = :a, failedCount = :f, lastAttemptOutcome = :o, ' +
          'version = version + :one, syncSeq = :seq, updatedAt = :now',
        ConditionExpression: NOT_CLOSED,
        ExpressionAttributeNames: { '#state': 'state' },
        ExpressionAttributeValues: {
          ':state': state,
          ':a': acceptedCount,
          ':f': failedCount,
          ':o': lastAttemptOutcome,
          ':one': 1,
          ':now': new Date((deps.nowMs ?? Date.now)()).toISOString(),
        },
      });
    }, sequenceRetry);
  } catch (err) {
    // Acknowledged in between: the acknowledgement already set the final state.
    if (cancellationReasonsOf(err)?.[1]?.Code !== 'ConditionalCheckFailed') throw err;
  }
}

/** False if this attempt already exists, so a duplicate invocation sends nothing. */
async function createAttempt(deps: AlertDeps, nowMs: number, item: Record<string, unknown>): Promise<boolean> {
  try {
    await deps.doc.send(
      new PutCommand({
        TableName: deps.config.notificationAttemptsTable,
        Item: {
          ...item,
          status: 'SCHEDULED',
          createdAt: new Date(nowMs).toISOString(),
          expiresAtEpoch: Math.floor(nowMs / 1000) + ATTEMPT_RETENTION_SECONDS,
        },
        ConditionExpression: 'attribute_not_exists(attemptId)',
      }),
    );
    return true;
  } catch (err) {
    if ((err as Error).name === 'ConditionalCheckFailedException') return false;
    throw err;
  }
}

export async function sendToDevice(
  deps: AlertDeps,
  deviceId: string | undefined,
  data: Record<string, string>,
): Promise<PushResult> {
  const device = deviceId
    ? (await deps.doc.send(new GetCommand({ TableName: deps.config.devicesTable, Key: { deviceId } }))).Item
    : undefined;
  if (!device || device.revokedAt) return { ok: false, code: 'NO_DEVICE', retryable: false };
  // Invariant I2: a shed phone is never sent an alert.
  if (device.role !== 'CARETAKER') return { ok: false, code: 'NOT_A_CARETAKER_DEVICE', retryable: false };
  if (!device.fcmToken || device.fcmTokenInvalidAt) return { ok: false, code: 'NO_PUSH_TOKEN', retryable: false };

  const result = await deps.sender.send(device.fcmToken as string, data);
  if (!result.ok && result.invalidToken) {
    await deps.doc.send(
      new UpdateCommand({
        TableName: deps.config.devicesTable,
        Key: { deviceId },
        UpdateExpression: 'SET fcmTokenInvalidAt = :now',
        ExpressionAttributeValues: { ':now': new Date((deps.nowMs ?? Date.now)()).toISOString() },
      }),
    );
  }
  return result;
}

async function finishAttempt(
  deps: AlertDeps,
  incidentId: string,
  attemptId: string,
  result: PushResult,
): Promise<void> {
  await deps.doc.send(
    new UpdateCommand({
      TableName: deps.config.notificationAttemptsTable,
      Key: { incidentId, attemptId },
      UpdateExpression: result.ok
        ? 'SET #status = :s, fcmMessageId = :m, sentAt = :now'
        : 'SET #status = :s, #error = :e',
      ExpressionAttributeNames: result.ok ? { '#status': 'status' } : { '#status': 'status', '#error': 'error' },
      ExpressionAttributeValues: result.ok
        ? { ':s': 'SENT', ':m': result.messageId, ':now': new Date((deps.nowMs ?? Date.now)()).toISOString() }
        : { ':s': 'FAILED', ':e': { code: result.code, retryable: result.retryable } },
    }),
  );
}

/** Sends the already recorded test attempts. No incident and no escalation. */
export async function sendTestAlerts(testId: string, deps: AlertDeps): Promise<void> {
  const res = await deps.doc.send(
    new QueryCommand({
      TableName: deps.config.notificationAttemptsTable,
      KeyConditionExpression: 'incidentId = :i',
      ExpressionAttributeValues: { ':i': testId },
      ConsistentRead: true,
    }),
  );
  for (const attempt of res.Items ?? []) {
    if (attempt.status !== 'SCHEDULED') continue;
    const result = await sendToDevice(deps, attempt.deviceId as string | undefined, {
      type: 'ALERT',
      incidentId: testId,
      attemptId: attempt.attemptId as string,
      attemptType: 'TEST',
      attemptNumber: '1',
      stepIndex: '0',
      shedName: String(attempt.shedName ?? ''),
      occurredAt: String(attempt.createdAt),
    });
    await finishAttempt(deps, testId, attempt.attemptId as string, result);
  }
}

/** Tells every phone that was alerted to stop ringing. Sync stays the source of truth if this is lost. */
export async function sendIncidentUpdate(incidentId: string, deps: AlertDeps): Promise<void> {
  const res = await deps.doc.send(
    new QueryCommand({
      TableName: deps.config.notificationAttemptsTable,
      KeyConditionExpression: 'incidentId = :i',
      ExpressionAttributeValues: { ':i': incidentId },
      ConsistentRead: true,
    }),
  );
  const deviceIds = new Set((res.Items ?? []).map((a) => a.deviceId as string | undefined).filter(Boolean));
  for (const deviceId of deviceIds) {
    await sendToDevice(deps, deviceId, { type: 'INCIDENT_UPDATE', incidentId });
  }
}
