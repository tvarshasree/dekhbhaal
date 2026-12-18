import { ConditionalCheckFailedException } from '@aws-sdk/client-dynamodb';
import { GetCommand, TransactWriteCommand, type DynamoDBDocumentClient } from '@aws-sdk/lib-dynamodb';
import type { APIGatewayProxyEventV2, APIGatewayProxyStructuredResultV2 } from 'aws-lambda';
import { requireShedDevice, requireShedMember, type AuthContext } from '../lib/authz';
import type { BackendConfig } from '../lib/config';
import { ApiError, jsonResponse } from '../lib/errors';
import { cancellationReasonsOf } from '../lib/txn';
import { parseJsonBody, requireIsoTimestamp, requireNonEmptyString } from '../lib/validation';

export const ALLOWED_MONITORING_STATES = new Set(['MONITORING', 'STOPPED', 'UNAVAILABLE', 'NOT_STARTED']);
export const HEARTBEAT_STALE_AFTER_MINUTES = 45;
export const HEARTBEAT_STALE_THRESHOLD_MS = HEARTBEAT_STALE_AFTER_MINUTES * 60 * 1000;

export interface HeartbeatDeps {
  doc: DynamoDBDocumentClient;
  config: BackendConfig;
  nowMs?: () => number;
}

interface ShedStatusRow {
  shedId: string;
  shedName: string;
  activeShedDeviceId?: string;
  monitoringState?: string;
  lastHeartbeatAt?: string;
  openIncidentId?: string;
}

interface OpenIncidentRow {
  incidentId: string;
  state: string;
  openedAt: string;
}

function requireBoolean(value: unknown, field: string): boolean {
  if (typeof value !== 'boolean') {
    throw new ApiError(400, 'VALIDATION_FAILED', `Field '${field}' must be a boolean.`, false, { field });
  }
  return value;
}

export async function handlePostHeartbeat(
  event: APIGatewayProxyEventV2,
  shedId: string,
  auth: AuthContext,
  requestId: string,
  deps: HeartbeatDeps,
): Promise<APIGatewayProxyStructuredResultV2> {
  const body = parseJsonBody(event);
  const monitoringState = requireNonEmptyString(body.monitoringState, 'monitoringState', 32);
  if (!ALLOWED_MONITORING_STATES.has(monitoringState)) {
    throw new ApiError(400, 'VALIDATION_FAILED', 'Invalid monitoringState value.', false, { field: 'monitoringState' });
  }
  const charging = requireBoolean(body.charging, 'charging');
  const notificationsEnabled = requireBoolean(body.notificationsEnabled, 'notificationsEnabled');
  const batteryOptimizationExempt = requireBoolean(body.batteryOptimizationExempt, 'batteryOptimizationExempt');

  if (typeof body.pendingEvents !== 'number' || !Number.isInteger(body.pendingEvents) || body.pendingEvents < 0) {
    throw new ApiError(400, 'VALIDATION_FAILED', 'pendingEvents must be a non-negative integer.', false, {
      field: 'pendingEvents',
    });
  }
  const pendingEvents = body.pendingEvents;

  let batteryPct: number | undefined;
  if (body.batteryPct !== undefined && body.batteryPct !== null) {
    if (
      typeof body.batteryPct !== 'number' ||
      !Number.isInteger(body.batteryPct) ||
      body.batteryPct < 0 ||
      body.batteryPct > 100
    ) {
      throw new ApiError(400, 'VALIDATION_FAILED', 'batteryPct must be an integer between 0 and 100.', false, {
        field: 'batteryPct',
      });
    }
    batteryPct = body.batteryPct;
  }
  const deviceTime = requireIsoTimestamp(body.deviceTime, 'deviceTime');

  const shedRes = await deps.doc.send(new GetCommand({ TableName: deps.config.shedsTable, Key: { shedId } }));
  const shed = shedRes.Item as ShedStatusRow | undefined;
  if (!shed) {
    throw new ApiError(404, 'NOT_FOUND', 'Shed not found.');
  }
  requireShedDevice(auth, shedId, shed.activeShedDeviceId);

  const nowMs = (deps.nowMs ?? Date.now)();
  const nowIso = new Date(nowMs).toISOString();

  try {
    await deps.doc.send(
      new TransactWriteCommand({
        TransactItems: [
          {
            Update: {
              TableName: deps.config.shedsTable,
              Key: { shedId },
              UpdateExpression:
                'SET lastHeartbeatAt = :nowIso, monitoringState = :ms, lastHeartbeatTelemetry = :tel',
              ConditionExpression: 'attribute_exists(shedId) AND activeShedDeviceId = :devId',
              ExpressionAttributeValues: {
                ':nowIso': nowIso,
                ':ms': monitoringState,
                ':devId': auth.deviceId,
                ':tel': {
                  charging,
                  ...(batteryPct !== undefined ? { batteryPct } : {}),
                  pendingEvents,
                  notificationsEnabled,
                  batteryOptimizationExempt,
                  deviceTime,
                },
              },
            },
          },
          {
            Update: {
              TableName: deps.config.devicesTable,
              Key: { deviceId: auth.deviceId },
              UpdateExpression: 'SET lastSeenAt = :nowIso',
              ConditionExpression: 'attribute_not_exists(revokedAt)',
              ExpressionAttributeValues: { ':nowIso': nowIso },
            },
          },
        ],
      }),
    );
  } catch (err) {
    const reasons = cancellationReasonsOf(err);
    if (reasons || err instanceof ConditionalCheckFailedException) {
      throw new ApiError(403, 'FORBIDDEN_ROLE', 'Device is not active for heartbeat reporting.');
    }
    throw err;
  }

  return {
    statusCode: 204,
    headers: { 'x-request-id': requestId },
    body: '',
  };
}

export type HeartbeatStatus = 'FRESH' | 'STALE' | 'NEVER';

export function computeHeartbeatStatus(lastHeartbeatAt: string | undefined, nowMs: number): HeartbeatStatus {
  if (!lastHeartbeatAt) return 'NEVER';
  const parsed = Date.parse(lastHeartbeatAt);
  if (Number.isNaN(parsed)) return 'NEVER';
  return nowMs - parsed > HEARTBEAT_STALE_THRESHOLD_MS ? 'STALE' : 'FRESH';
}

export async function handleGetShedStatus(
  shedId: string,
  auth: AuthContext,
  requestId: string,
  deps: HeartbeatDeps,
): Promise<APIGatewayProxyStructuredResultV2> {
  requireShedMember(auth, shedId);
  const nowMs = (deps.nowMs ?? Date.now)();

  const shedRes = await deps.doc.send(new GetCommand({ TableName: deps.config.shedsTable, Key: { shedId } }));
  const shed = shedRes.Item as ShedStatusRow | undefined;
  if (!shed) {
    throw new ApiError(404, 'NOT_FOUND', 'Shed not found.');
  }

  let openIncident: OpenIncidentRow | null = null;
  if (shed.openIncidentId) {
    const incRes = await deps.doc.send(
      new GetCommand({ TableName: deps.config.incidentsTable, Key: { incidentId: shed.openIncidentId } }),
    );
    const inc = incRes.Item as OpenIncidentRow | undefined;
    if (inc && inc.state !== 'RESOLVED') {
      openIncident = {
        incidentId: inc.incidentId,
        state: inc.state,
        openedAt: inc.openedAt,
      };
    }
  }

  const heartbeatStatus = computeHeartbeatStatus(shed.lastHeartbeatAt, nowMs);

  return jsonResponse(
    200,
    {
      shedId: shed.shedId,
      shedName: shed.shedName,
      // STALE heartbeat never overwrites reported monitoringState.
      monitoringState: shed.monitoringState ?? 'NOT_STARTED',
      lastHeartbeatAt: shed.lastHeartbeatAt ?? null,
      heartbeatStatus,
      staleAfterMinutes: HEARTBEAT_STALE_AFTER_MINUTES,
      openIncident,
    },
    requestId,
  );
}
