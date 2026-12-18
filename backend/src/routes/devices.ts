import { ConditionalCheckFailedException } from '@aws-sdk/client-dynamodb';
import { GetCommand, UpdateCommand, type DynamoDBDocumentClient } from '@aws-sdk/lib-dynamodb';
import type { APIGatewayProxyEventV2, APIGatewayProxyStructuredResultV2 } from 'aws-lambda';
import type { CredentialRecord } from '../handlers/authorizer';
import type { AuthContext } from '../lib/authz';
import type { BackendConfig } from '../lib/config';
import { newBearerToken, sha256Hex } from '../lib/crypto';
import { ApiError, jsonResponse } from '../lib/errors';
import { parseJsonBody, requireNonEmptyString } from '../lib/validation';
import { OWNER_TOKEN_LIFETIME_MS, TOKEN_LIFETIME_MS } from './setup';

export const REFRESH_GRACE_SECONDS = 5 * 60;

export interface DevicesDeps {
  doc: DynamoDBDocumentClient;
  config: BackendConfig;
  nowMs?: () => number;
}

interface RefreshTargetSpec {
  tableName: string;
  key: Record<string, string>;
  lifetimeMs: number;
  lastActivityAttr: 'lastSeenAt' | 'lastUsedAt';
  buildBody: (token: string, expiresAt: string) => Record<string, string>;
}

function targetForAuth(auth: AuthContext, config: BackendConfig): RefreshTargetSpec {
  if (auth.tokenScope === 'SHED_OWNER') {
    const credId = auth.ownerCredentialId ?? auth.deviceId;
    return {
      tableName: config.ownerSessionsTable,
      key: { ownerCredentialId: credId },
      lifetimeMs: OWNER_TOKEN_LIFETIME_MS,
      lastActivityAttr: 'lastUsedAt',
      buildBody: (token, expiresAt) => ({ ownerToken: token, ownerTokenExpiresAt: expiresAt }),
    };
  }
  return {
    tableName: config.devicesTable,
    key: { deviceId: auth.deviceId },
    lifetimeMs: TOKEN_LIFETIME_MS,
    lastActivityAttr: 'lastSeenAt',
    buildBody: (token, expiresAt) => ({ deviceToken: token, tokenExpiresAt: expiresAt }),
  };
}

/**
 * Concurrency-safe, idempotent token rotation.
 * Handles `Devices` (SHED_DEVICE / CARETAKER) and `OwnerSessions` (SHED_OWNER) completely independently.
 * - Requires `refreshOpId`.
 * - Owner refresh mutates only `OwnerSessions`, never touching `Devices` hashes, versions, or grace deadlines.
 * - Simultaneous requests with different `refreshOpId`s cannot overwrite an already-returned token.
 * - Retrying the same `refreshOpId` with `previousTokenHash` within grace rotates `currentTokenHash`
 *   without extending the original `previousTokenValidUntil` deadline.
 */
export async function handleRefreshDevice(
  event: APIGatewayProxyEventV2,
  auth: AuthContext,
  requestId: string,
  deps: DevicesDeps,
): Promise<APIGatewayProxyStructuredResultV2> {
  const body = parseJsonBody(event);
  const refreshOpId = requireNonEmptyString(body.refreshOpId, 'refreshOpId', 128);

  const nowMs = (deps.nowMs ?? Date.now)();
  const nowEpoch = Math.floor(nowMs / 1000);
  const nowIso = new Date(nowMs).toISOString();
  const target = targetForAuth(auth, deps.config);

  const res = await deps.doc.send(
    new GetCommand({
      TableName: target.tableName,
      Key: target.key,
    }),
  );
  const record = res.Item as CredentialRecord | undefined;
  if (!record) {
    throw new ApiError(401, 'UNAUTHENTICATED', 'Credential not found.');
  }
  if (record.revokedAt) {
    throw new ApiError(401, 'TOKEN_REVOKED', 'Credential has been revoked.');
  }
  if (Date.parse(record.tokenExpiresAt) <= nowMs) {
    throw new ApiError(401, 'TOKEN_EXPIRED', 'Token has expired.');
  }

  const newToken = newBearerToken();
  const newHash = sha256Hex(newToken);
  const newExpiresAt = new Date(nowMs + target.lifetimeMs).toISOString();

  if (auth.tokenMatchType === 'CURRENT') {
    if (record.currentTokenHash !== auth.matchedTokenHash) {
      throw new ApiError(409, 'CONFLICT', 'Token state changed concurrently.', true);
    }
    if (record.lastRefreshOpId === refreshOpId) {
      throw new ApiError(409, 'CONFLICT', 'Refresh operation already completed with the current token.', false);
    }

    const graceUntil = nowEpoch + REFRESH_GRACE_SECONDS;
    try {
      await deps.doc.send(
        new UpdateCommand({
          TableName: target.tableName,
          Key: target.key,
          UpdateExpression: `SET previousTokenHash = :prevHash, previousTokenValidUntil = :graceUntil, currentTokenHash = :newHash, tokenExpiresAt = :newExp, lastRefreshOpId = :opId, tokenVersion = tokenVersion + :one, ${target.lastActivityAttr} = :nowIso`,
          ConditionExpression:
            'attribute_not_exists(revokedAt) AND currentTokenHash = :prevHash AND tokenVersion = :ver',
          ExpressionAttributeValues: {
            ':prevHash': auth.matchedTokenHash,
            ':graceUntil': graceUntil,
            ':newHash': newHash,
            ':newExp': newExpiresAt,
            ':opId': refreshOpId,
            ':one': 1,
            ':nowIso': nowIso,
            ':ver': record.tokenVersion,
          },
        }),
      );
    } catch (err) {
      if (
        err instanceof ConditionalCheckFailedException ||
        (err as { name?: string })?.name === 'ConditionalCheckFailedException'
      ) {
        throw new ApiError(409, 'CONFLICT', 'Concurrent token refresh lost.', true);
      }
      throw err;
    }

    return jsonResponse(200, target.buildBody(newToken, newExpiresAt), requestId);
  }

  // auth.tokenMatchType === 'PREVIOUS': only valid for retrying the exact same lost refreshOpId within original grace.
  const graceDeadline = record.previousTokenValidUntil ?? 0;
  if (nowEpoch > graceDeadline) {
    throw new ApiError(401, 'TOKEN_ROTATED', 'Previous token grace window expired.');
  }
  if (record.lastRefreshOpId !== refreshOpId) {
    throw new ApiError(
      409,
      'CONFLICT',
      'A newer refresh operation already succeeded; cannot invalidate its token with an old token.',
      false,
    );
  }

  try {
    await deps.doc.send(
      new UpdateCommand({
        TableName: target.tableName,
        Key: target.key,
        // Never extend previousTokenValidUntil on retry.
        UpdateExpression: `SET currentTokenHash = :newHash, tokenExpiresAt = :newExp, tokenVersion = tokenVersion + :one, ${target.lastActivityAttr} = :nowIso`,
        ConditionExpression:
          'attribute_not_exists(revokedAt) AND previousTokenHash = :prevHash AND previousTokenValidUntil >= :nowEpoch AND lastRefreshOpId = :opId AND tokenVersion = :ver',
        ExpressionAttributeValues: {
          ':newHash': newHash,
          ':newExp': newExpiresAt,
          ':one': 1,
          ':nowIso': nowIso,
          ':prevHash': auth.matchedTokenHash,
          ':nowEpoch': nowEpoch,
          ':opId': refreshOpId,
          ':ver': record.tokenVersion,
        },
      }),
    );
  } catch (err) {
    if (
      err instanceof ConditionalCheckFailedException ||
      (err as { name?: string })?.name === 'ConditionalCheckFailedException'
    ) {
      throw new ApiError(409, 'CONFLICT', 'Concurrent token refresh retry conflicted.', true);
    }
    throw err;
  }

  return jsonResponse(200, target.buildBody(newToken, newExpiresAt), requestId);
}
