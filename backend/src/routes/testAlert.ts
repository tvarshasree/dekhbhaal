import { GetCommand, PutCommand, QueryCommand, type DynamoDBDocumentClient } from '@aws-sdk/lib-dynamodb';
import type { APIGatewayProxyEventV2, APIGatewayProxyStructuredResultV2 } from 'aws-lambda';
import type { AlertInvoker } from '../lib/alertClients';
import { requireShedMember, type AuthContext } from '../lib/authz';
import type { BackendConfig } from '../lib/config';
import { newId } from '../lib/crypto';
import { ApiError, jsonResponse } from '../lib/errors';
import { optionalString, parseJsonBody } from '../lib/validation';

export interface TestAlertDeps {
  doc: DynamoDBDocumentClient;
  config: BackendConfig;
  alerts: AlertInvoker;
  nowMs?: () => number;
}

export async function handleTestAlert(
  event: APIGatewayProxyEventV2,
  shedId: string,
  auth: AuthContext,
  requestId: string,
  deps: TestAlertDeps,
): Promise<APIGatewayProxyStructuredResultV2> {
  requireShedMember(auth, shedId);
  const only = event.body ? optionalString(parseJsonBody(event).caretakerId, 'caretakerId', 64) : undefined;

  const shed = (await deps.doc.send(new GetCommand({ TableName: deps.config.shedsTable, Key: { shedId } }))).Item;
  const users = await deps.doc.send(
    new QueryCommand({
      TableName: deps.config.usersTable,
      IndexName: 'shedId-index',
      KeyConditionExpression: 'shedId = :s',
      ExpressionAttributeValues: { ':s': shedId },
    }),
  );
  const targets = (users.Items ?? []).filter((u) => u.role === 'CARETAKER' && (!only || u.userId === only));
  if (targets.length === 0) {
    throw new ApiError(404, 'NOT_FOUND', 'No matching caretaker.');
  }

  const nowMs = (deps.nowMs ?? Date.now)();
  const testId = newId('test');
  const attempts: Array<{ attemptId: string; status: string }> = [];
  for (const user of targets) {
    const attemptId = `${testId}#${user.userId}`;
    await deps.doc.send(
      new PutCommand({
        TableName: deps.config.notificationAttemptsTable,
        Item: {
          incidentId: testId,
          attemptId,
          caretakerId: user.userId,
          deviceId: user.deviceId,
          shedName: shed?.shedName,
          attemptType: 'TEST',
          status: 'SCHEDULED',
          createdAt: new Date(nowMs).toISOString(),
          expiresAtEpoch: Math.floor(nowMs / 1000) + 7 * 24 * 60 * 60,
        },
      }),
    );
    attempts.push({ attemptId, status: 'SCHEDULED' });
  }
  await deps.alerts.invoke({ kind: 'test', testId });
  return jsonResponse(202, { attempts }, requestId);
}
