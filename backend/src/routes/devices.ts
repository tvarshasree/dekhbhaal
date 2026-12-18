import { GetCommand, UpdateCommand, type DynamoDBDocumentClient } from '@aws-sdk/lib-dynamodb';
import { ConditionalCheckFailedException } from '@aws-sdk/client-dynamodb';
import type { APIGatewayProxyEventV2, APIGatewayProxyStructuredResultV2 } from 'aws-lambda';
import type { CredentialRecord } from '../handlers/authorizer';
import type { BackendConfig } from '../lib/config';
import { newBearerToken, sha256Hex, timingSafeEqualHex } from '../lib/crypto';
import { ApiError, jsonResponse } from '../lib/errors';
import { defaultLogger, type RedactingLogger } from '../lib/logger';
import { DEVICE_REFRESH_LIFETIME_SECONDS, OWNER_REFRESH_LIFETIME_SECONDS, parseRefreshToken } from '../lib/refresh';
import { parseJsonBody, requireNonEmptyString } from '../lib/validation';
import { OWNER_TOKEN_LIFETIME_MS, TOKEN_LIFETIME_MS } from './setup';

/** How long the replaced access token stays usable, for requests already in flight. */
export const REFRESH_GRACE_SECONDS = 5 * 60;

export interface DevicesDeps {
  doc: DynamoDBDocumentClient;
  config: BackendConfig;
  logger?: RedactingLogger;
  nowMs?: () => number;
}

function targetFor(credentialId: string, config: BackendConfig) {
  if (credentialId.startsWith('o-')) {
    return {
      tableName: config.ownerSessionsTable,
      key: { ownerCredentialId: credentialId },
      lifetimeMs: OWNER_TOKEN_LIFETIME_MS,
      refreshLifetimeSeconds: OWNER_REFRESH_LIFETIME_SECONDS,
      lastActivityAttr: 'lastUsedAt',
      buildBody: (token: string, expiresAt: string, refreshExpiresAt: string) => ({
        ownerToken: token,
        ownerTokenExpiresAt: expiresAt,
        ownerRefreshExpiresAt: refreshExpiresAt,
      }),
    };
  }
  return {
    tableName: config.devicesTable,
    key: { deviceId: credentialId },
    lifetimeMs: TOKEN_LIFETIME_MS,
    refreshLifetimeSeconds: DEVICE_REFRESH_LIFETIME_SECONDS,
    lastActivityAttr: 'lastSeenAt',
    buildBody: (token: string, expiresAt: string, refreshExpiresAt: string) => ({
      deviceToken: token,
      tokenExpiresAt: expiresAt,
      deviceRefreshExpiresAt: refreshExpiresAt,
    }),
  };
}

function invalidRefreshToken(): ApiError {
  return new ApiError(401, 'REFRESH_TOKEN_INVALID', 'Refresh token is not valid.');
}

/**
 * Single-use refresh rotation, authenticated by the refresh credential alone (no bearer access token).
 * The client generates the next secret and sends only its hash, so a lost response never requires
 * accepting a consumed credential: the client retries with the secret it already holds.
 * `Devices` and `OwnerSessions` records rotate independently.
 */
export async function handleRefreshDevice(
  event: APIGatewayProxyEventV2,
  requestId: string,
  deps: DevicesDeps,
): Promise<APIGatewayProxyStructuredResultV2> {
  const logger = deps.logger ?? defaultLogger;
  const body = parseJsonBody(event);
  const refreshToken = requireNonEmptyString(body.refreshToken, 'refreshToken', 200);
  const nextHash = requireNonEmptyString(body.nextRefreshTokenHash, 'nextRefreshTokenHash', 64);
  if (!/^[0-9a-f]{64}$/.test(nextHash)) {
    throw new ApiError(400, 'VALIDATION_FAILED', 'nextRefreshTokenHash must be a SHA-256 hex digest.', false, {
      field: 'nextRefreshTokenHash',
    });
  }
  const parsed = parseRefreshToken(refreshToken);
  if (!parsed) throw invalidRefreshToken();

  const nowMs = (deps.nowMs ?? Date.now)();
  const nowEpoch = Math.floor(nowMs / 1000);
  const target = targetFor(parsed.credentialId, deps.config);

  const res = await deps.doc.send(
    new GetCommand({ TableName: target.tableName, Key: target.key, ConsistentRead: true }),
  );
  const record = res.Item as CredentialRecord | undefined;
  const presentedHash = sha256Hex(parsed.secret);
  // Verify the secret before reporting anything about the credential's state.
  if (!record?.refreshTokenHash || !timingSafeEqualHex(presentedHash, record.refreshTokenHash)) {
    if (record?.previousRefreshTokenHash === presentedHash) {
      logger.warn('refresh_token_reused', { credentialId: parsed.credentialId, shedId: record.shedId });
    }
    throw invalidRefreshToken();
  }
  if (record.revokedAt) {
    throw new ApiError(401, 'TOKEN_REVOKED', 'Credential has been revoked.');
  }
  if ((record.refreshExpiresAt ?? 0) <= nowEpoch) {
    throw new ApiError(401, 'REFRESH_TOKEN_EXPIRED', 'Refresh token has expired.');
  }
  if (nextHash === record.refreshTokenHash) {
    throw new ApiError(400, 'VALIDATION_FAILED', 'The next refresh token must differ.', false, {
      field: 'nextRefreshTokenHash',
    });
  }

  const newToken = newBearerToken();
  const newExpiresAt = new Date(nowMs + target.lifetimeMs).toISOString();
  const refreshExpiresAtEpoch = nowEpoch + target.refreshLifetimeSeconds;

  // An expired access token must not come back to life as the "previous" token.
  const oldExpiryEpoch = Math.floor(Date.parse(record.tokenExpiresAt) / 1000);
  const keepPrevious = oldExpiryEpoch > nowEpoch;

  const set = [
    'currentTokenHash = :newHash',
    'tokenExpiresAt = :newExp',
    'refreshTokenHash = :nextRefresh',
    'previousRefreshTokenHash = :usedRefresh',
    'refreshExpiresAt = :refreshExp',
    'tokenVersion = tokenVersion + :one',
    `${target.lastActivityAttr} = :nowIso`,
    ...(keepPrevious ? ['previousTokenHash = currentTokenHash', 'previousTokenValidUntil = :graceUntil'] : []),
  ];

  try {
    await deps.doc.send(
      new UpdateCommand({
        TableName: target.tableName,
        Key: target.key,
        UpdateExpression: `SET ${set.join(', ')}${keepPrevious ? '' : ' REMOVE previousTokenHash, previousTokenValidUntil'}`,
        ConditionExpression:
          'attribute_not_exists(revokedAt) AND refreshTokenHash = :usedRefresh AND refreshExpiresAt > :nowEpoch',
        ExpressionAttributeValues: {
          ':newHash': sha256Hex(newToken),
          ':newExp': newExpiresAt,
          ':nextRefresh': nextHash,
          ':usedRefresh': presentedHash,
          ':refreshExp': refreshExpiresAtEpoch,
          ':one': 1,
          ':nowIso': new Date(nowMs).toISOString(),
          ':nowEpoch': nowEpoch,
          ...(keepPrevious ? { ':graceUntil': Math.min(nowEpoch + REFRESH_GRACE_SECONDS, oldExpiryEpoch) } : {}),
        },
      }),
    );
  } catch (err) {
    if (
      err instanceof ConditionalCheckFailedException ||
      (err as { name?: string })?.name === 'ConditionalCheckFailedException'
    ) {
      // Another request consumed (or revoked) this credential first.
      throw invalidRefreshToken();
    }
    throw err;
  }

  return jsonResponse(
    200,
    target.buildBody(newToken, newExpiresAt, new Date(refreshExpiresAtEpoch * 1000).toISOString()),
    requestId,
  );
}
