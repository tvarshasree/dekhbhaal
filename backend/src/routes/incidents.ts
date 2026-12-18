import { GetCommand, QueryCommand, type DynamoDBDocumentClient } from '@aws-sdk/lib-dynamodb';
import type { APIGatewayProxyEventV2, APIGatewayProxyStructuredResultV2 } from 'aws-lambda';
import { requireShedMember, type AuthContext } from '../lib/authz';
import type { BackendConfig } from '../lib/config';
import {
  SHED_CHANGES_RETENTION_SECONDS,
  signPageToken,
  signSyncCursor,
  verifyPageToken,
  verifySyncCursor,
} from '../lib/cursor';
import { ApiError, jsonResponse } from '../lib/errors';

export interface IncidentsDeps {
  doc: DynamoDBDocumentClient;
  config: BackendConfig;
  nowMs?: () => number;
}

interface ShedChangeRow {
  shedId: string;
  seq: number;
  incidentId: string;
  changeType: string;
  snapshot: Record<string, unknown>;
  at: string;
  expiresAtEpoch?: number;
}

export async function handleListIncidents(
  event: APIGatewayProxyEventV2,
  shedId: string,
  auth: AuthContext,
  requestId: string,
  deps: IncidentsDeps,
): Promise<APIGatewayProxyStructuredResultV2> {
  requireShedMember(auth, shedId);
  const nowEpoch = Math.floor((deps.nowMs ?? Date.now)() / 1000);

  const rawLimit = event.queryStringParameters?.limit;
  const limit = rawLimit ? Number(rawLimit) : 20;
  if (!Number.isInteger(limit) || limit < 1 || limit > 100) {
    throw new ApiError(400, 'VALIDATION_FAILED', 'limit must be an integer between 1 and 100.', false, {
      field: 'limit',
    });
  }

  const rawPageToken = event.queryStringParameters?.pageToken;
  const exclusiveStartKey = rawPageToken
    ? verifyPageToken(rawPageToken, shedId, deps.config.cursorHmacSecret, nowEpoch)
    : undefined;

  const res = await deps.doc.send(
    new QueryCommand({
      TableName: deps.config.incidentsTable,
      IndexName: 'shedId-openedAt-index',
      KeyConditionExpression: 'shedId = :s',
      ExpressionAttributeValues: { ':s': shedId },
      ScanIndexForward: false,
      Limit: limit,
      ...(exclusiveStartKey ? { ExclusiveStartKey: exclusiveStartKey } : {}),
    }),
  );

  const nextPageToken = res.LastEvaluatedKey
    ? signPageToken(shedId, res.LastEvaluatedKey as Record<string, unknown>, deps.config.cursorHmacSecret, nowEpoch)
    : null;

  return jsonResponse(
    200,
    {
      incidents: res.Items ?? [],
      nextPageToken,
    },
    requestId,
  );
}

export async function handleGetIncident(
  incidentId: string,
  auth: AuthContext,
  requestId: string,
  deps: IncidentsDeps,
): Promise<APIGatewayProxyStructuredResultV2> {
  const res = await deps.doc.send(
    new GetCommand({
      TableName: deps.config.incidentsTable,
      Key: { incidentId },
    }),
  );
  const incident = res.Item as { incidentId: string; shedId: string } | undefined;
  if (!incident) {
    throw new ApiError(404, 'NOT_FOUND', 'Incident not found.');
  }
  requireShedMember(auth, incident.shedId);

  const [eventsRes, actionsRes, attemptsRes] = await Promise.all([
    deps.doc.send(
      new QueryCommand({
        TableName: deps.config.eventsTable,
        IndexName: 'incidentId-index',
        KeyConditionExpression: 'incidentId = :i',
        ExpressionAttributeValues: { ':i': incidentId },
      }),
    ),
    deps.doc.send(
      new QueryCommand({
        TableName: deps.config.responseActionsTable,
        KeyConditionExpression: 'incidentId = :i',
        ExpressionAttributeValues: { ':i': incidentId },
      }),
    ),
    deps.doc.send(
      new QueryCommand({
        TableName: deps.config.notificationAttemptsTable,
        KeyConditionExpression: 'incidentId = :i',
        ExpressionAttributeValues: { ':i': incidentId },
      }),
    ),
  ]);

  return jsonResponse(
    200,
    {
      incident,
      events: eventsRes.Items ?? [],
      actions: actionsRes.Items ?? [],
      attemptsSummary: {
        total: (attemptsRes.Items ?? []).length,
      },
    },
    requestId,
  );
}

export async function handleSyncChanges(
  event: APIGatewayProxyEventV2,
  shedId: string,
  auth: AuthContext,
  requestId: string,
  deps: IncidentsDeps,
): Promise<APIGatewayProxyStructuredResultV2> {
  requireShedMember(auth, shedId);
  const nowMs = (deps.nowMs ?? Date.now)();
  const nowEpoch = Math.floor(nowMs / 1000);

  const shedRes = await deps.doc.send(new GetCommand({ TableName: deps.config.shedsTable, Key: { shedId } }));
  const shed = shedRes.Item as { shedId: string; syncSeq: number } | undefined;
  if (!shed) {
    throw new ApiError(404, 'NOT_FOUND', 'Shed not found.');
  }

  const rawLimit = event.queryStringParameters?.limit;
  const limit = rawLimit ? Number(rawLimit) : 100;
  if (!Number.isInteger(limit) || limit < 1 || limit > 100) {
    throw new ApiError(400, 'VALIDATION_FAILED', 'limit must be between 1 and 100.', false, { field: 'limit' });
  }

  const rawCursor = event.queryStringParameters?.cursor;
  if (!rawCursor) {
    const snapRes = await deps.doc.send(
      new QueryCommand({
        TableName: deps.config.incidentsTable,
        IndexName: 'shedId-openedAt-index',
        KeyConditionExpression: 'shedId = :s',
        ExpressionAttributeValues: { ':s': shedId },
        ScanIndexForward: false,
        Limit: 50,
      }),
    );
    return jsonResponse(
      200,
      {
        snapshot: snapRes.Items ?? [],
        nextCursor: signSyncCursor(shedId, shed.syncSeq, deps.config.cursorHmacSecret),
        hasMore: false,
      },
      requestId,
    );
  }

  const cursorSeq = verifySyncCursor(rawCursor, shedId, deps.config.cursorHmacSecret);
  if (cursorSeq > shed.syncSeq) {
    throw new ApiError(400, 'VALIDATION_FAILED', 'Sync cursor sequence is ahead of shed state.');
  }
  if (cursorSeq === shed.syncSeq) {
    return jsonResponse(200, { changes: [], nextCursor: rawCursor, hasMore: false }, requestId);
  }

  const queryRes = await deps.doc.send(
    new QueryCommand({
      TableName: deps.config.shedChangesTable,
      KeyConditionExpression: 'shedId = :s AND seq > :seq',
      ExpressionAttributeValues: { ':s': shedId, ':seq': cursorSeq },
      ScanIndexForward: true,
      ConsistentRead: true,
      Limit: limit,
    }),
  );

  const items = (queryRes.Items ?? []) as ShedChangeRow[];
  if (items.length === 0 || items[0].seq !== cursorSeq + 1) {
    throw new ApiError(410, 'CURSOR_EXPIRED', 'Change history for this cursor is no longer retained.');
  }

  // Enforce retention window by retained history age even if DynamoDB TTL has not physically deleted old rows.
  const firstAgeSeconds = nowEpoch - Math.floor(Date.parse(items[0].at) / 1000);
  const physicallyPastExpiry = items[0].expiresAtEpoch !== undefined && items[0].expiresAtEpoch <= nowEpoch;
  if (physicallyPastExpiry || firstAgeSeconds > SHED_CHANGES_RETENTION_SECONDS) {
    throw new ApiError(410, 'CURSOR_EXPIRED', 'Sync cursor exceeded the 30-day change retention window.');
  }

  const lastSeq = items[items.length - 1].seq;
  const hasMore = Boolean(queryRes.LastEvaluatedKey) && lastSeq < shed.syncSeq;

  return jsonResponse(
    200,
    {
      changes: items.map((c) => ({
        seq: c.seq,
        incidentId: c.incidentId,
        changeType: c.changeType,
        snapshot: c.snapshot,
        at: c.at,
      })),
      nextCursor: signSyncCursor(shedId, lastSeq, deps.config.cursorHmacSecret),
      hasMore,
    },
    requestId,
  );
}
