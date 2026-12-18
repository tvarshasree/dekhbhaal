import { GetCommand, QueryCommand, type DynamoDBDocumentClient } from '@aws-sdk/lib-dynamodb';
import type { APIGatewayRequestAuthorizerEventV2, APIGatewaySimpleAuthorizerWithContextResult } from 'aws-lambda';
import type { AuthContext, DeviceRole, TokenScope, UserRole } from '../lib/authz';
import { loadConfig, type BackendConfig } from '../lib/config';
import { sha256Hex } from '../lib/crypto';
import { createDynamoClients } from '../lib/dynamo';
import { ApiError } from '../lib/errors';
import { defaultLogger, type RedactingLogger } from '../lib/logger';
import { headerOf } from '../lib/validation';

export interface CredentialRecord {
  deviceId?: string;
  ownerCredentialId?: string;
  userId?: string;
  ownerUserId?: string;
  shedId: string;
  role: DeviceRole;
  currentTokenHash?: string;
  previousTokenHash?: string;
  previousTokenValidUntil?: number;
  tokenExpiresAt: string;
  tokenVersion: number;
  refreshTokenHash?: string;
  previousRefreshTokenHash?: string;
  refreshExpiresAt?: number;
  revokedAt?: string;
  revokedReason?: string;
}

export type DeviceRecord = CredentialRecord;
export type OwnerSessionRecord = CredentialRecord;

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

async function queryCredentialByHash(
  doc: DynamoDBDocumentClient,
  tableName: string,
  tokenHash: string,
): Promise<{ record: CredentialRecord; matchType: 'CURRENT' | 'PREVIOUS' } | undefined> {
  const currentRes = await doc.send(
    new QueryCommand({
      TableName: tableName,
      IndexName: 'currentTokenHash-index',
      KeyConditionExpression: 'currentTokenHash = :h',
      ExpressionAttributeValues: { ':h': tokenHash },
      Limit: 1,
    }),
  );
  const cur = currentRes.Items?.[0] as CredentialRecord | undefined;
  if (cur) return { record: cur, matchType: 'CURRENT' };

  const prevRes = await doc.send(
    new QueryCommand({
      TableName: tableName,
      IndexName: 'previousTokenHash-index',
      KeyConditionExpression: 'previousTokenHash = :h',
      ExpressionAttributeValues: { ':h': tokenHash },
      Limit: 1,
    }),
  );
  const prev = prevRes.Items?.[0] as CredentialRecord | undefined;
  if (prev) return { record: prev, matchType: 'PREVIOUS' };
  return undefined;
}

/**
 * Resolves a Bearer token across `Devices` and `OwnerSessions` GSIs (`currentTokenHash-index` and `previousTokenHash-index`).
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

  let found = await queryCredentialByHash(deps.doc, deps.config.devicesTable, tokenHash);
  let isOwnerSession = false;

  if (!found) {
    found = await queryCredentialByHash(deps.doc, deps.config.ownerSessionsTable, tokenHash);
    isOwnerSession = Boolean(found);
  }

  if (!found) {
    throw new ApiError(401, 'UNAUTHENTICATED', 'Unknown bearer token.');
  }

  const { record, matchType } = found;
  const resolvedUserId = isOwnerSession ? record.ownerUserId! : record.userId!;
  const principalId = isOwnerSession ? record.ownerCredentialId! : record.deviceId!;

  // Revocation overrides both current and previous tokens immediately in DB.
  if (record.revokedAt) {
    logger.warn('auth_token_revoked', { principalId, shedId: record.shedId, isOwnerSession });
    throw new ApiError(401, 'TOKEN_REVOKED', 'Token has been revoked.');
  }

  const expiresMs = Date.parse(record.tokenExpiresAt);
  if (Number.isNaN(expiresMs) || expiresMs <= nowMs) {
    logger.warn('auth_token_expired', { principalId, shedId: record.shedId, isOwnerSession });
    throw new ApiError(401, 'TOKEN_EXPIRED', 'Token has expired.');
  }

  if (matchType === 'PREVIOUS') {
    const graceUntil = record.previousTokenValidUntil ?? 0;
    if (nowEpoch > graceUntil) {
      logger.warn('auth_token_rotated_past_grace', { principalId, shedId: record.shedId, isOwnerSession });
      throw new ApiError(401, 'TOKEN_ROTATED', 'Rotated token used after grace period.');
    }
  }

  const userRes = await deps.doc.send(
    new GetCommand({
      TableName: deps.config.usersTable,
      Key: { userId: resolvedUserId },
    }),
  );
  const user = userRes.Item as UserRecord | undefined;
  if (!user) {
    throw new ApiError(401, 'UNAUTHENTICATED', 'Credential owner user not found.');
  }

  const tokenScope: TokenScope = isOwnerSession ? 'SHED_OWNER' : (record.role as 'SHED_DEVICE' | 'CARETAKER');

  return {
    deviceId: isOwnerSession ? record.ownerCredentialId! : record.deviceId!,
    ...(isOwnerSession ? { ownerCredentialId: record.ownerCredentialId! } : {}),
    userId: resolvedUserId,
    userRole: user.role,
    deviceRole: isOwnerSession ? 'SHED_OWNER' : record.role,
    tokenScope,
    shedId: record.shedId,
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
        ...(ctx.ownerCredentialId ? { ownerCredentialId: ctx.ownerCredentialId } : {}),
        userId: ctx.userId,
        userRole: ctx.userRole,
        deviceRole: ctx.deviceRole,
        tokenScope: ctx.tokenScope,
        shedId: ctx.shedId,
        tokenMatchType: ctx.tokenMatchType,
        matchedTokenHash: ctx.matchedTokenHash,
      },
    };
  } catch (err) {
    // A simple-response deny reaches the client as a bare 403 with no error code, which it cannot tell apart
    // from a real role rejection. Let auth failures through with only `authError`; the API answers 401.
    // Any other failure throws, so the gateway returns 5xx and the client retries.
    if (err instanceof ApiError && err.statusCode === 401) {
      return { isAuthorized: true, context: { authError: err.code } };
    }
    throw err;
  }
}

export const handler = async (event: APIGatewayRequestAuthorizerEventV2) => authorizeEvent(event);
