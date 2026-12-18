import { GetCommand, QueryCommand, type DynamoDBDocumentClient } from '@aws-sdk/lib-dynamodb';
import type { APIGatewayRequestAuthorizerEventV2, APIGatewaySimpleAuthorizerWithContextResult } from 'aws-lambda';
import type { AuthContext, DeviceRole, UserRole } from '../lib/authz';
import { loadConfig, type BackendConfig } from '../lib/config';
import { sha256Hex } from '../lib/crypto';
import { createDynamoClients } from '../lib/dynamo';
import { ApiError } from '../lib/errors';
import { defaultLogger, type RedactingLogger } from '../lib/logger';
import { headerOf } from '../lib/validation';

export interface DeviceRecord {
  deviceId: string;
  userId: string;
  shedId: string;
  role: DeviceRole;
  currentTokenHash?: string;
  previousTokenHash?: string;
  previousTokenValidUntil?: number;
  tokenExpiresAt: string;
  tokenVersion: number;
  lastRefreshOpId?: string;
  revokedAt?: string;
  revokedReason?: string;
}

export interface UserRecord {
  userId: string;
  shedId: string;
  role: UserRole;
  name: string;
}

export interface AuthorizerDeps {
  doc: DynamoDBDocumentClient;
  config: BackendConfig;
  logger?: RedactingLogger;
  nowMs?: () => number;
}

/**
 * Resolves a Bearer token against currentTokenHash-index and previousTokenHash-index.
 * Revocation overrides both current and previous tokens.
 * Note: API Gateway HTTP API caches authorizer Allow/Deny results for 60 seconds per header.
 */
export async function authenticateBearer(
  authHeader: string | undefined,
  deps: AuthorizerDeps,
): Promise<AuthContext> {
  const logger = deps.logger ?? defaultLogger;
  const nowMs = (deps.nowMs ?? Date.now)();
  const nowEpoch = Math.floor(nowMs / 1000);

  if (!authHeader || !authHeader.startsWith('Bearer ')) {
    throw new ApiError(401, 'UNAUTHENTICATED', 'Missing bearer token.');
  }
  const token = authHeader.slice('Bearer '.length).trim();
  if (!token) {
    throw new ApiError(401, 'UNAUTHENTICATED', 'Empty bearer token.');
  }

  const tokenHash = sha256Hex(token);

  const currentRes = await deps.doc.send(
    new QueryCommand({
      TableName: deps.config.devicesTable,
      IndexName: 'currentTokenHash-index',
      KeyConditionExpression: 'currentTokenHash = :h',
      ExpressionAttributeValues: { ':h': tokenHash },
      Limit: 1,
    }),
  );

  let device = currentRes.Items?.[0] as DeviceRecord | undefined;
  let matchType: 'CURRENT' | 'PREVIOUS' = 'CURRENT';

  if (!device) {
    const prevRes = await deps.doc.send(
      new QueryCommand({
        TableName: deps.config.devicesTable,
        IndexName: 'previousTokenHash-index',
        KeyConditionExpression: 'previousTokenHash = :h',
        ExpressionAttributeValues: { ':h': tokenHash },
        Limit: 1,
      }),
    );
    device = prevRes.Items?.[0] as DeviceRecord | undefined;
    matchType = 'PREVIOUS';
  }

  if (!device) {
    throw new ApiError(401, 'UNAUTHENTICATED', 'Unknown bearer token.');
  }

  // Revocation overrides both current and previous tokens immediately in DB.
  if (device.revokedAt) {
    logger.warn('auth_token_revoked', { deviceId: device.deviceId, shedId: device.shedId });
    throw new ApiError(401, 'TOKEN_REVOKED', 'Device token has been revoked.');
  }

  const expiresMs = Date.parse(device.tokenExpiresAt);
  if (Number.isNaN(expiresMs) || expiresMs <= nowMs) {
    logger.warn('auth_token_expired', { deviceId: device.deviceId, shedId: device.shedId });
    throw new ApiError(401, 'TOKEN_EXPIRED', 'Device token has expired.');
  }

  if (matchType === 'PREVIOUS') {
    const graceUntil = device.previousTokenValidUntil ?? 0;
    if (nowEpoch > graceUntil) {
      logger.warn('auth_token_rotated_past_grace', { deviceId: device.deviceId, shedId: device.shedId });
      throw new ApiError(401, 'TOKEN_ROTATED', 'Rotated token used after grace period.');
    }
  }

  const userRes = await deps.doc.send(
    new GetCommand({
      TableName: deps.config.usersTable,
      Key: { userId: device.userId },
    }),
  );
  const user = userRes.Item as UserRecord | undefined;
  if (!user) {
    throw new ApiError(401, 'UNAUTHENTICATED', 'Device owner user not found.');
  }

  return {
    deviceId: device.deviceId,
    userId: device.userId,
    userRole: user.role,
    deviceRole: device.role,
    shedId: device.shedId,
    tokenMatchType: matchType,
    matchedTokenHash: tokenHash,
  };
}

let cachedDeps: AuthorizerDeps | undefined;
function getDefaultDeps(): AuthorizerDeps {
  if (!cachedDeps) {
    const config = loadConfig();
    const { doc } = createDynamoClients(config);
    cachedDeps = { doc, config };
  }
  return cachedDeps;
}

export type AuthorizerContext = Record<string, string>;

export async function authorizeEvent(
  event: APIGatewayRequestAuthorizerEventV2,
  deps: AuthorizerDeps = getDefaultDeps(),
): Promise<APIGatewaySimpleAuthorizerWithContextResult<AuthorizerContext>> {
  try {
    const authHeader = headerOf(event.headers, 'authorization');
    const ctx = await authenticateBearer(authHeader, deps);
    return {
      isAuthorized: true,
      context: {
        deviceId: ctx.deviceId,
        userId: ctx.userId,
        userRole: ctx.userRole,
        deviceRole: ctx.deviceRole,
        shedId: ctx.shedId,
        tokenMatchType: ctx.tokenMatchType,
        matchedTokenHash: ctx.matchedTokenHash,
      },
    };
  } catch {
    return {
      isAuthorized: false,
      context: {},
    };
  }
}

export const handler = async (event: APIGatewayRequestAuthorizerEventV2) => authorizeEvent(event);
