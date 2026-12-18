import { ConditionalCheckFailedException } from '@aws-sdk/client-dynamodb';
import { GetCommand, UpdateCommand, type DynamoDBDocumentClient } from '@aws-sdk/lib-dynamodb';
import type { APIGatewayProxyEventV2, APIGatewayProxyStructuredResultV2 } from 'aws-lambda';
import type { DeviceRecord } from '../handlers/authorizer';
import type { AuthContext } from '../lib/authz';
import type { BackendConfig } from '../lib/config';
import { newBearerToken, sha256Hex } from '../lib/crypto';
import { ApiError, jsonResponse } from '../lib/errors';
import { parseJsonBody, requireNonEmptyString } from '../lib/validation';
import { TOKEN_LIFETIME_MS } from './setup';

export const REFRESH_GRACE_SECONDS = 5 * 60;

export interface DevicesDeps {
  doc: DynamoDBDocumentClient;
  config: BackendConfig;
  nowMs?: () => number;
}

/**
 * Concurrency-safe, idempotent token rotation.
 * - Requires `refreshOpId`.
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

  const res = await deps.doc.send(
    new GetCommand({
      TableName: deps.config.devicesTable,
      Key: { deviceId: auth.deviceId },
    }),
  );
  const device = res.Item as DeviceRecord | undefined;
  if (!device) {
    throw new ApiError(401, 'UNAUTHENTICATED', 'Device not found.');
  }
  if (device.revokedAt) {
    throw new ApiError(401, 'TOKEN_REVOKED', 'Device has been revoked.');
  }
  if (Date.parse(device.tokenExpiresAt) <= nowMs) {
    throw new ApiError(401, 'TOKEN_EXPIRED', 'Device token has expired.');
  }

  const newToken = newBearerToken();
  const newHash = sha256Hex(newToken);
  const newExpiresAt = new Date(nowMs + TOKEN_LIFETIME_MS).toISOString();

  if (auth.tokenMatchType === 'CURRENT') {
    if (device.currentTokenHash !== auth.matchedTokenHash) {
      throw new ApiError(409, 'CONFLICT', 'Token state changed concurrently.', true);
    }
    if (device.lastRefreshOpId === refreshOpId) {
      throw new ApiError(409, 'CONFLICT', 'Refresh operation already completed with the current token.', false);
    }

    const graceUntil = nowEpoch + REFRESH_GRACE_SECONDS;
    try {
      await deps.doc.send(
        new UpdateCommand({
          TableName: deps.config.devicesTable,
          Key: { deviceId: auth.deviceId },
          UpdateExpression:
            'SET previousTokenHash = :prevHash, previousTokenValidUntil = :graceUntil, currentTokenHash = :newHash, tokenExpiresAt = :newExp, lastRefreshOpId = :opId, tokenVersion = tokenVersion + :one, lastSeenAt = :nowIso',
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
            ':ver': device.tokenVersion,
          },
        }),
      );
    } catch (err) {
      if (err instanceof ConditionalCheckFailedException || (err as { name?: string })?.name === 'ConditionalCheckFailedException') {
        throw new ApiError(409, 'CONFLICT', 'Concurrent token refresh lost.', true);
      }
      throw err;
    }

    return jsonResponse(200, { deviceToken: newToken, tokenExpiresAt: newExpiresAt }, requestId);
  }

  // auth.tokenMatchType === 'PREVIOUS': only valid for retrying the exact same lost refreshOpId within original grace.
  const graceDeadline = device.previousTokenValidUntil ?? 0;
  if (nowEpoch > graceDeadline) {
    throw new ApiError(401, 'TOKEN_ROTATED', 'Previous token grace window expired.');
  }
  if (device.lastRefreshOpId !== refreshOpId) {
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
        TableName: deps.config.devicesTable,
        Key: { deviceId: auth.deviceId },
        // Never extend previousTokenValidUntil on retry.
        UpdateExpression:
          'SET currentTokenHash = :newHash, tokenExpiresAt = :newExp, tokenVersion = tokenVersion + :one, lastSeenAt = :nowIso',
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
          ':ver': device.tokenVersion,
        },
      }),
    );
  } catch (err) {
    if (err instanceof ConditionalCheckFailedException || (err as { name?: string })?.name === 'ConditionalCheckFailedException') {
      throw new ApiError(409, 'CONFLICT', 'Concurrent token refresh retry conflicted.', true);
    }
    throw err;
  }

  return jsonResponse(200, { deviceToken: newToken, tokenExpiresAt: newExpiresAt }, requestId);
}
