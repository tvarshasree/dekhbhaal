import { GetCommand, TransactWriteCommand, UpdateCommand, type DynamoDBDocumentClient } from '@aws-sdk/lib-dynamodb';
import type { APIGatewayProxyEventV2, APIGatewayProxyStructuredResultV2 } from 'aws-lambda';
import type { BackendConfig } from '../lib/config';
import { newBearerToken, newId, sha256Hex, timingSafeEqualHex } from '../lib/crypto';
import { ApiError, jsonResponse } from '../lib/errors';
import { cancellationReasonsOf, runTransactionWithRetry } from '../lib/txn';
import {
  ALLOWED_LANGUAGES,
  headerOf,
  optionalString,
  parseJsonBody,
  requireNonEmptyString,
} from '../lib/validation';
import { DEVICE_REFRESH_LIFETIME_SECONDS, issueRefreshToken, OWNER_REFRESH_LIFETIME_SECONDS } from '../lib/refresh';

export const RECOVERY_WINDOW_SECONDS = 24 * 60 * 60;
export const SETUP_RETENTION_SECONDS = 90 * 24 * 60 * 60;
export const MAX_SETUP_RECOVERY_SUCCESSES = 5;
export const MAX_SETUP_RECOVERY_FAILURES = 5;
export const TOKEN_LIFETIME_MS = 30 * 24 * 60 * 60 * 1000;
export const OWNER_TOKEN_LIFETIME_MS = 7 * 24 * 60 * 60 * 1000;

export interface SetupDeps {
  doc: DynamoDBDocumentClient;
  config: BackendConfig;
  nowMs?: () => number;
}

interface SetupIdempotencyItem {
  setupKey: string;
  farmId: string;
  shedId: string;
  userId: string;
  deviceId: string;
  ownerCredentialId: string;
  recoverySecretHash?: string;
  recoveryExpiresAtEpoch: number;
  recoverySuccessCount: number;
  failedRecoveryAttempts: number;
  version: number;
}

const DEFAULT_POLICY = {
  ackTimeoutMin: 5,
  repeatIntervalMin: 5,
  maxAttempts: 3,
  stopEscalationOnChargingResumed: false,
};

export async function handleSetupShed(
  event: APIGatewayProxyEventV2,
  requestId: string,
  deps: SetupDeps,
): Promise<APIGatewayProxyStructuredResultV2> {
  const body = parseJsonBody(event);
  const farmName = requireNonEmptyString(body.farmName, 'farmName', 100);
  const shedName = requireNonEmptyString(body.shedName, 'shedName', 100);
  const ownerName = requireNonEmptyString(body.ownerName, 'ownerName', 100);
  const language = requireNonEmptyString(body.language, 'language', 10);
  if (!ALLOWED_LANGUAGES.has(language)) {
    throw new ApiError(400, 'VALIDATION_FAILED', 'Unsupported language.', false, { field: 'language' });
  }
  const appVersion = optionalString(body.appVersion, 'appVersion', 32) ?? '0.1.0';
  const idempotencyKey = optionalString(headerOf(event.headers, 'idempotency-key'), 'Idempotency-Key', 128);
  const recoverySecret = optionalString(body.recoverySecret, 'recoverySecret', 256);
  if (recoverySecret !== undefined && recoverySecret.length < 16) {
    throw new ApiError(400, 'VALIDATION_FAILED', 'recoverySecret must be at least 16 characters.', false, {
      field: 'recoverySecret',
    });
  }

  const nowMs = (deps.nowMs ?? Date.now)();
  const nowEpoch = Math.floor(nowMs / 1000);
  const nowIso = new Date(nowMs).toISOString();
  const tokenExpiresAt = new Date(nowMs + TOKEN_LIFETIME_MS).toISOString();
  const ownerTokenExpiresAt = new Date(nowMs + OWNER_TOKEN_LIFETIME_MS).toISOString();

  const farmId = newId('f');
  const shedId = newId('s');
  const userId = newId('u');
  const deviceId = newId('d');
  const ownerCredentialId = newId('o');
  const rawToken = newBearerToken();
  const tokenHash = sha256Hex(rawToken);
  const rawOwnerToken = newBearerToken();
  const ownerTokenHash = sha256Hex(rawOwnerToken);
  const setupKey = idempotencyKey ? sha256Hex(idempotencyKey) : undefined;
  const deviceRefresh = issueRefreshToken(deviceId, nowEpoch, DEVICE_REFRESH_LIFETIME_SECONDS);
  const ownerRefresh = issueRefreshToken(ownerCredentialId, nowEpoch, OWNER_REFRESH_LIFETIME_SECONDS);

  const transactItems: NonNullable<ConstructorParameters<typeof TransactWriteCommand>[0]['TransactItems']> = [];

  if (setupKey) {
    transactItems.push({
      Put: {
        TableName: deps.config.setupIdempotencyTable,
        Item: {
          setupKey,
          farmId,
          shedId,
          userId,
          deviceId,
          ownerCredentialId,
          ...(recoverySecret ? { recoverySecretHash: sha256Hex(recoverySecret) } : {}),
          recoveryExpiresAtEpoch: nowEpoch + RECOVERY_WINDOW_SECONDS,
          recoverySuccessCount: 0,
          failedRecoveryAttempts: 0,
          version: 1,
          expiresAtEpoch: nowEpoch + SETUP_RETENTION_SECONDS,
          createdAt: nowIso,
        },
        ConditionExpression: 'attribute_not_exists(setupKey)',
      },
    });
  }

  transactItems.push(
    {
      Put: {
        TableName: deps.config.usersTable,
        Item: {
          userId,
          shedId,
          name: ownerName,
          role: 'SHED_OWNER',
          language,
          createdAt: nowIso,
        },
        ConditionExpression: 'attribute_not_exists(userId)',
      },
    },
    {
      Put: {
        TableName: deps.config.shedsTable,
        Item: {
          shedId,
          farmId,
          farmName,
          shedName,
          ownerUserId: userId,
          activeShedDeviceId: deviceId,
          alertPolicy: DEFAULT_POLICY,
          syncSeq: 0,
          version: 1,
          activeCodes: [],
          monitoringState: 'NOT_STARTED',
          createdAt: nowIso,
        },
        ConditionExpression: 'attribute_not_exists(shedId)',
      },
    },
    {
      Put: {
        TableName: deps.config.devicesTable,
        Item: {
          deviceId,
          userId,
          shedId,
          role: 'SHED_DEVICE',
          currentTokenHash: tokenHash,
          tokenExpiresAt,
          refreshTokenHash: deviceRefresh.hash,
          refreshExpiresAt: deviceRefresh.expiresAtEpoch,
          tokenVersion: 1,
          appVersion,
          lastSeenAt: nowIso,
        },
        ConditionExpression: 'attribute_not_exists(deviceId)',
      },
    },
    {
      Put: {
        TableName: deps.config.ownerSessionsTable,
        Item: {
          ownerCredentialId,
          ownerUserId: userId,
          shedId,
          role: 'SHED_OWNER',
          currentTokenHash: ownerTokenHash,
          tokenExpiresAt: ownerTokenExpiresAt,
          refreshTokenHash: ownerRefresh.hash,
          refreshExpiresAt: ownerRefresh.expiresAtEpoch,
          tokenVersion: 1,
          lastUsedAt: nowIso,
          createdAt: nowIso,
        },
        ConditionExpression: 'attribute_not_exists(ownerCredentialId)',
      },
    },
  );

  try {
    await runTransactionWithRetry(() => deps.doc.send(new TransactWriteCommand({ TransactItems: transactItems })));
    return jsonResponse(
      201,
      {
        farmId,
        shedId,
        userId,
        deviceId,
        deviceToken: rawToken,
        tokenExpiresAt,
        ownerCredentialId,
        ownerToken: rawOwnerToken,
        ownerTokenExpiresAt,
        deviceRefreshToken: deviceRefresh.token,
        deviceRefreshExpiresAt: deviceRefresh.expiresAt,
        ownerRefreshToken: ownerRefresh.token,
        ownerRefreshExpiresAt: ownerRefresh.expiresAt,
        alertPolicy: DEFAULT_POLICY,
      },
      requestId,
    );
  } catch (err) {
    const reasons = cancellationReasonsOf(err);
    if (!setupKey || !reasons || reasons[0]?.Code !== 'ConditionalCheckFailed') {
      throw err;
    }
  }

  // Idempotency key already exists: verify recoverySecret and window strictly (never return token on key alone).
  const existingRes = await deps.doc.send(
    new GetCommand({
      TableName: deps.config.setupIdempotencyTable,
      Key: { setupKey },
    }),
  );
  const existing = existingRes.Item as SetupIdempotencyItem | undefined;
  if (!existing) {
    throw new ApiError(409, 'SETUP_ALREADY_COMPLETED', 'Setup already exists for this idempotency key.');
  }
  if (nowEpoch >= existing.recoveryExpiresAtEpoch) {
    throw new ApiError(410, 'SETUP_RECOVERY_EXPIRED', 'The 24-hour setup recovery window has expired.');
  }
  if (existing.failedRecoveryAttempts >= MAX_SETUP_RECOVERY_FAILURES) {
    throw new ApiError(409, 'SETUP_ALREADY_COMPLETED', 'Setup recovery is locked due to failed verification attempts.');
  }

  const secretMatches =
    Boolean(existing.recoverySecretHash) &&
    Boolean(recoverySecret) &&
    timingSafeEqualHex(sha256Hex(recoverySecret!), existing.recoverySecretHash!);

  if (!secretMatches) {
    await deps.doc
      .send(
        new UpdateCommand({
          TableName: deps.config.setupIdempotencyTable,
          Key: { setupKey },
          UpdateExpression: 'SET failedRecoveryAttempts = failedRecoveryAttempts + :one, version = version + :one',
          ConditionExpression: 'attribute_exists(setupKey)',
          ExpressionAttributeValues: { ':one': 1 },
        }),
      )
      .catch(() => undefined);
    throw new ApiError(409, 'SETUP_ALREADY_COMPLETED', 'Setup already exists; valid recoverySecret is required.');
  }

  if (existing.recoverySuccessCount >= MAX_SETUP_RECOVERY_SUCCESSES) {
    throw new ApiError(429, 'RATE_LIMITED', 'Maximum setup recovery rotations exceeded.', true, undefined, 3600);
  }

  const rotatedToken = newBearerToken();
  const rotatedHash = sha256Hex(rotatedToken);
  const rotatedExpiresAt = new Date(nowMs + TOKEN_LIFETIME_MS).toISOString();
  const rotatedOwnerToken = newBearerToken();
  const rotatedOwnerHash = sha256Hex(rotatedOwnerToken);
  const rotatedOwnerExpiresAt = new Date(nowMs + OWNER_TOKEN_LIFETIME_MS).toISOString();

  const recoveredDeviceRefresh = issueRefreshToken(existing.deviceId, nowEpoch, DEVICE_REFRESH_LIFETIME_SECONDS);
  const recoveredOwnerRefresh = issueRefreshToken(
    existing.ownerCredentialId,
    nowEpoch,
    OWNER_REFRESH_LIFETIME_SECONDS,
  );

  await runTransactionWithRetry(
    () =>
      deps.doc.send(
        new TransactWriteCommand({
          TransactItems: [
            {
              Update: {
                TableName: deps.config.setupIdempotencyTable,
                Key: { setupKey },
                UpdateExpression:
                  'SET recoverySuccessCount = recoverySuccessCount + :one, version = version + :one, lastRecoveredAt = :nowIso',
                ConditionExpression:
                  'recoveryExpiresAtEpoch > :nowEpoch AND recoverySuccessCount < :maxSuccess AND failedRecoveryAttempts < :maxFail AND version = :ver',
                ExpressionAttributeValues: {
                  ':one': 1,
                  ':nowIso': nowIso,
                  ':nowEpoch': nowEpoch,
                  ':maxSuccess': MAX_SETUP_RECOVERY_SUCCESSES,
                  ':maxFail': MAX_SETUP_RECOVERY_FAILURES,
                  ':ver': existing.version,
                },
              },
            },
            {
              Update: {
                TableName: deps.config.devicesTable,
                Key: { deviceId: existing.deviceId },
                UpdateExpression:
                  'SET currentTokenHash = :newHash, tokenExpiresAt = :newExp, refreshTokenHash = :refresh, refreshExpiresAt = :refreshExp, tokenVersion = tokenVersion + :one, lastSeenAt = :nowIso REMOVE previousTokenHash, previousTokenValidUntil, previousRefreshTokenHash',
                ConditionExpression: 'attribute_not_exists(revokedAt)',
                ExpressionAttributeValues: {
                  ':newHash': rotatedHash,
                  ':newExp': rotatedExpiresAt,
                  ':refresh': recoveredDeviceRefresh.hash,
                  ':refreshExp': recoveredDeviceRefresh.expiresAtEpoch,
                  ':one': 1,
                  ':nowIso': nowIso,
                },
              },
            },
            {
              Update: {
                TableName: deps.config.ownerSessionsTable,
                Key: { ownerCredentialId: existing.ownerCredentialId },
                UpdateExpression:
                  'SET currentTokenHash = :newHash, tokenExpiresAt = :newExp, refreshTokenHash = :refresh, refreshExpiresAt = :refreshExp, tokenVersion = tokenVersion + :one, lastUsedAt = :nowIso REMOVE previousTokenHash, previousTokenValidUntil, previousRefreshTokenHash',
                ConditionExpression: 'attribute_not_exists(revokedAt)',
                ExpressionAttributeValues: {
                  ':newHash': rotatedOwnerHash,
                  ':newExp': rotatedOwnerExpiresAt,
                  ':refresh': recoveredOwnerRefresh.hash,
                  ':refreshExp': recoveredOwnerRefresh.expiresAtEpoch,
                  ':one': 1,
                  ':nowIso': nowIso,
                },
              },
            },
          ],
        }),
      ),
    {
      isRetryableCancel: (reasons) => reasons.some((r) => r.Code === 'TransactionConflict'),
    },
  ).catch((err) => {
    if (err instanceof ApiError) throw err;
    const reasons = cancellationReasonsOf(err);
    if (reasons) {
      throw new ApiError(409, 'CONFLICT', 'Setup recovery conflicted with a concurrent or revoked update.', true);
    }
    throw err;
  });

  return jsonResponse(
    200,
    {
      farmId: existing.farmId,
      shedId: existing.shedId,
      userId: existing.userId,
      deviceId: existing.deviceId,
      deviceToken: rotatedToken,
      tokenExpiresAt: rotatedExpiresAt,
      ownerCredentialId: existing.ownerCredentialId,
      ownerToken: rotatedOwnerToken,
      ownerTokenExpiresAt: rotatedOwnerExpiresAt,
      deviceRefreshToken: recoveredDeviceRefresh.token,
      deviceRefreshExpiresAt: recoveredDeviceRefresh.expiresAt,
      ownerRefreshToken: recoveredOwnerRefresh.token,
      ownerRefreshExpiresAt: recoveredOwnerRefresh.expiresAt,
      alertPolicy: DEFAULT_POLICY,
    },
    requestId,
  );
}
