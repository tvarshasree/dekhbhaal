import { GetCommand, type DynamoDBDocumentClient } from '@aws-sdk/lib-dynamodb';
import type { APIGatewayProxyStructuredResultV2 } from 'aws-lambda';
import type { AlertInvoker } from '../lib/alertClients';
import { requireShedMember, type AuthContext } from '../lib/authz';
import type { BackendConfig } from '../lib/config';
import { ApiError, jsonResponse } from '../lib/errors';
import { defaultLogger, type RedactingLogger } from '../lib/logger';
import { getIncident, sequenceRetry, writeIncident, type AlertDeps } from '../lib/runStep';
import { cancellationReasonsOf, runTransactionWithRetry } from '../lib/txn';

export interface AcknowledgeDeps {
  doc: DynamoDBDocumentClient;
  config: BackendConfig;
  alerts: AlertInvoker;
  logger?: RedactingLogger;
  nowMs?: () => number;
}

/** Stops further escalation. Repeating it, or losing the race to another caretaker, is not an error. */
export async function handleAcknowledge(
  incidentId: string,
  auth: AuthContext,
  requestId: string,
  deps: AcknowledgeDeps,
): Promise<APIGatewayProxyStructuredResultV2> {
  if (auth.tokenScope !== 'CARETAKER' || auth.userRole !== 'CARETAKER') {
    throw new ApiError(403, 'FORBIDDEN_ROLE', 'Only a caretaker can acknowledge an alert.');
  }
  const store = { ...deps, sender: undefined, scheduler: undefined } as unknown as AlertDeps;
  const user = (await deps.doc.send(new GetCommand({ TableName: deps.config.usersTable, Key: { userId: auth.userId } })))
    .Item;

  let effective = false;
  const incident = await (async () => {
    try {
      await runTransactionWithRetry(async () => {
        effective = false;
        const current = await getIncident(incidentId, store);
        if (!current) throw new ApiError(404, 'NOT_FOUND', 'Incident not found.');
        requireShedMember(auth, current.shedId);
        if (current.ackAt || current.resolvedAt) return;
        const nowIso = new Date((deps.nowMs ?? Date.now)()).toISOString();
        const ackBy = { userId: auth.userId, name: String(user?.name ?? '') };
        await writeIncident(store, current, { state: 'ACKNOWLEDGED', ackAt: nowIso, ackBy }, {
          UpdateExpression:
            'SET #state = :state, ackAt = :now, ackBy = :by, ackActionType = :type, version = version + :one, ' +
            'syncSeq = :seq, updatedAt = :now REMOVE alertPending, nextStepDueAt, dueBucket',
          ConditionExpression: 'attribute_not_exists(ackAt) AND attribute_not_exists(resolvedAt)',
          ExpressionAttributeNames: { '#state': 'state' },
          ExpressionAttributeValues: {
            ':state': 'ACKNOWLEDGED',
            ':now': nowIso,
            ':by': ackBy,
            ':type': 'ACKNOWLEDGE',
            ':one': 1,
          },
        });
        effective = true;
      }, sequenceRetry);
    } catch (err) {
      // Someone else acknowledged in between; their answer is returned below.
      if (cancellationReasonsOf(err)?.[1]?.Code !== 'ConditionalCheckFailed') throw err;
    }
    return (await getIncident(incidentId, store))!;
  })();

  if (effective) {
    try {
      await deps.alerts.invoke({ kind: 'update', incidentId });
    } catch (err) {
      (deps.logger ?? defaultLogger).error('incident_update_invoke_failed', {
        incidentId,
        errorName: (err as Error)?.name,
      });
    }
  }
  return jsonResponse(
    200,
    {
      incidentId,
      state: incident.state,
      ackBy: incident.ackBy ?? null,
      ackAt: incident.ackAt ?? null,
      effective,
      syncSeq: incident.syncSeq,
    },
    requestId,
  );
}
