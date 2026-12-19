import { BatchGetCommand, GetCommand, TransactWriteCommand, type DynamoDBDocumentClient } from '@aws-sdk/lib-dynamodb';
import type { APIGatewayProxyEventV2, APIGatewayProxyStructuredResultV2 } from 'aws-lambda';
import { requireShedOwner, type AuthContext } from '../lib/authz';
import type { BackendConfig } from '../lib/config';
import { newBearerToken, newId, newPairingCode, sha256Hex } from '../lib/crypto';
import { ApiError, jsonResponse } from '../lib/errors';
import { JoinRateLimiter } from '../lib/rateLimit';
import { cancellationReasonsOf, runTransactionWithRetry } from '../lib/txn';
import { ALLOWED_LANGUAGES, optionalString, parseJsonBody, requireNonEmptyString } from '../lib/validation';
import { TOKEN_LIFETIME_MS } from './setup';
import { DEVICE_REFRESH_LIFETIME_SECONDS, issueRefreshToken } from '../lib/refresh';

export const PAIRING_CODE_TTL_SECONDS = 15 * 60;
export const MAX_ACTIVE_PAIRING_CODES = 3;

export interface PairingDeps {
  doc: DynamoDBDocumentClient;
  config: BackendConfig;
  rateLimiter: JoinRateLimiter;
  nowMs?: () => number;
}

interface ActiveCodeRef {
  code: string;
  expiresAtEpoch: number;
}

interface ShedItem {
  shedId: string;
  shedName: string;
  ownerUserId: string;
  version: number;
  activeCodes?: ActiveCodeRef[];
}

interface PairingCodeItem {
  code: string;
  shedId: string;
  rank: 'PRIMARY' | 'BACKUP';
  backupOrder?: number;
  expiresAtEpoch: number;
  usedAt?: string;
}

export async function handleCreatePairingCode(
  event: APIGatewayProxyEventV2,
  shedId: string,
  auth: AuthContext,
  requestId: string,
  deps: PairingDeps,
): Promise<APIGatewayProxyStructuredResultV2> {
  const body = parseJsonBody(event);
  const rank = requireNonEmptyString(body.rank, 'rank', 16);
  if (rank !== 'PRIMARY' && rank !== 'BACKUP') {
    throw new ApiError(400, 'VALIDATION_FAILED', 'rank must be PRIMARY or BACKUP.', false, { field: 'rank' });
  }
  let backupOrder: number | undefined;
  if (rank === 'BACKUP') {
    if (typeof body.backupOrder !== 'number' || !Number.isInteger(body.backupOrder) || body.backupOrder < 1 || body.backupOrder > 10) {
      throw new ApiError(400, 'VALIDATION_FAILED', 'backupOrder must be an integer >= 1.', false, {
        field: 'backupOrder',
      });
    }
    backupOrder = body.backupOrder;
  }

  const nowMs = (deps.nowMs ?? Date.now)();
  const nowEpoch = Math.floor(nowMs / 1000);
  const nowIso = new Date(nowMs).toISOString();
  const expiresAtEpoch = nowEpoch + PAIRING_CODE_TTL_SECONDS;
  const expiresAtIso = new Date(expiresAtEpoch * 1000).toISOString();
  const code = newPairingCode();

  await runTransactionWithRetry(
    async () => {
      const shedRes = await deps.doc.send(
        new GetCommand({ TableName: deps.config.shedsTable, Key: { shedId } }),
      );
      const shed = shedRes.Item as ShedItem | undefined;
      if (!shed) {
        throw new ApiError(404, 'NOT_FOUND', 'Shed not found.');
      }
      requireShedOwner(auth, shedId, shed.ownerUserId);

      // Prune expired and already-used codes atomically before checking the max-3 cap.
      const candidates = (shed.activeCodes ?? []).filter((c) => c.expiresAtEpoch > nowEpoch);
      let stillActive: ActiveCodeRef[] = [];
      if (candidates.length > 0) {
        const batchRes = await deps.doc.send(
          new BatchGetCommand({
            RequestItems: {
              [deps.config.pairingCodesTable]: {
                Keys: candidates.map((c) => ({ code: c.code })),
              },
            },
          }),
        );
        const rows = (batchRes.Responses?.[deps.config.pairingCodesTable] ?? []) as PairingCodeItem[];
        const activeCodesSet = new Set(
          rows.filter((r) => !r.usedAt && r.expiresAtEpoch > nowEpoch).map((r) => r.code),
        );
        stillActive = candidates.filter((c) => activeCodesSet.has(c.code));
      }

      if (stillActive.length >= MAX_ACTIVE_PAIRING_CODES) {
        throw new ApiError(409, 'CONFLICT', 'Maximum of 3 active pairing codes reached for this shed.');
      }

      const nextActive = [...stillActive, { code, expiresAtEpoch }];
      await deps.doc.send(
        new TransactWriteCommand({
          TransactItems: [
            {
              Update: {
                TableName: deps.config.shedsTable,
                Key: { shedId },
                UpdateExpression: 'SET activeCodes = :codes, version = version + :one',
                ConditionExpression: 'version = :ver',
                ExpressionAttributeValues: {
                  ':codes': nextActive,
                  ':one': 1,
                  ':ver': shed.version,
                },
              },
            },
            {
              Put: {
                TableName: deps.config.pairingCodesTable,
                Item: {
                  code,
                  shedId,
                  rank,
                  ...(backupOrder !== undefined ? { backupOrder } : {}),
                  expiresAtEpoch,
                  createdByUserId: auth.userId,
                  createdAt: nowIso,
                },
                ConditionExpression: 'attribute_not_exists(code)',
              },
            },
          ],
        }),
      );
    },
    {
      isRetryableCancel: (reasons) => reasons[0]?.Code === 'ConditionalCheckFailed',
    },
  );

  return jsonResponse(
    201,
    {
      code,
      expiresAt: expiresAtIso,
      rank,
      ...(backupOrder !== undefined ? { backupOrder } : {}),
    },
    requestId,
  );
}

export async function handleCaretakerJoin(
  event: APIGatewayProxyEventV2,
  requestId: string,
  deps: PairingDeps,
): Promise<APIGatewayProxyStructuredResultV2> {
  const body = parseJsonBody(event);
  const pairingCode = requireNonEmptyString(body.pairingCode, 'pairingCode', 16);
  const name = requireNonEmptyString(body.name, 'name', 100);
  const language = requireNonEmptyString(body.language, 'language', 10);
  if (!ALLOWED_LANGUAGES.has(language)) {
    throw new ApiError(400, 'VALIDATION_FAILED', 'Unsupported language.', false, { field: 'language' });
  }
  const fcmToken = optionalString(body.fcmToken, 'fcmToken', 512);
  const notificationsEnabled = typeof body.notificationsEnabled === 'boolean' ? body.notificationsEnabled : true;
  const appVersion = optionalString(body.appVersion, 'appVersion', 32) ?? '0.1.0';

  const sourceIp = event.requestContext?.http?.sourceIp ?? 'unknown';
  await deps.rateLimiter.assertAllowed(sourceIp);

  const nowMs = (deps.nowMs ?? Date.now)();
  const nowEpoch = Math.floor(nowMs / 1000);
  const nowIso = new Date(nowMs).toISOString();

  const codeRes = await deps.doc.send(
    new GetCommand({ TableName: deps.config.pairingCodesTable, Key: { code: pairingCode } }),
  );
  const codeItem = codeRes.Item as PairingCodeItem | undefined;
  if (!codeItem) {
    await deps.rateLimiter.recordFailure(sourceIp);
    throw new ApiError(404, 'NOT_FOUND', 'Pairing code not found.');
  }
  if (codeItem.usedAt) {
    throw new ApiError(409, 'PAIRING_CODE_USED', 'This pairing code has already been used.', false, {
      field: 'pairingCode',
    });
  }
  // Explicit server clock check; never rely on async DynamoDB TTL deletion.
  if (codeItem.expiresAtEpoch <= nowEpoch) {
    throw new ApiError(410, 'PAIRING_CODE_EXPIRED', 'This pairing code has expired.', false, {
      field: 'pairingCode',
    });
  }

  const shedRes = await deps.doc.send(
    new GetCommand({ TableName: deps.config.shedsTable, Key: { shedId: codeItem.shedId } }),
  );
  const shed = shedRes.Item as ShedItem | undefined;
  if (!shed) {
    throw new ApiError(404, 'NOT_FOUND', 'Shed not found.');
  }

  const caretakerId = newId('u');
  const deviceId = newId('d');
  const rawToken = newBearerToken();
  const tokenHash = sha256Hex(rawToken);
  const tokenExpiresAt = new Date(nowMs + TOKEN_LIFETIME_MS).toISOString();
  const refresh = issueRefreshToken(deviceId, nowEpoch, DEVICE_REFRESH_LIFETIME_SECONDS);

  try {
    await runTransactionWithRetry(
      () =>
        deps.doc.send(
          new TransactWriteCommand({
            TransactItems: [
              {
                Update: {
                  TableName: deps.config.pairingCodesTable,
                  Key: { code: pairingCode },
                  UpdateExpression: 'SET usedAt = :nowIso, usedByUserId = :userId',
                  ConditionExpression: 'attribute_not_exists(usedAt) AND expiresAtEpoch > :nowEpoch',
                  ExpressionAttributeValues: {
                    ':nowIso': nowIso,
                    ':userId': caretakerId,
                    ':nowEpoch': nowEpoch,
                  },
                },
              },
              {
                Put: {
                  TableName: deps.config.usersTable,
                  Item: {
                    userId: caretakerId,
                    shedId: codeItem.shedId,
                    // Lets alert delivery find this caretaker's phone.
                    deviceId,
                    name,
                    role: 'CARETAKER',
                    caretakerRank: codeItem.rank,
                    ...(codeItem.backupOrder !== undefined ? { backupOrder: codeItem.backupOrder } : {}),
                    language,
                    notificationsEnabled,
                    createdAt: nowIso,
                  },
                  ConditionExpression: 'attribute_not_exists(userId)',
                },
              },
              {
                Put: {
                  TableName: deps.config.devicesTable,
                  Item: {
                    deviceId,
                    userId: caretakerId,
                    shedId: codeItem.shedId,
                    role: 'CARETAKER',
                    currentTokenHash: tokenHash,
                    tokenExpiresAt,
                    refreshTokenHash: refresh.hash,
                    refreshExpiresAt: refresh.expiresAtEpoch,
                    tokenVersion: 1,
                    ...(fcmToken ? { fcmToken } : {}),
                    appVersion,
                    lastSeenAt: nowIso,
                  },
                  ConditionExpression: 'attribute_not_exists(deviceId)',
                },
              },
            ],
          }),
        ),
      { isRetryableCancel: (reasons) => reasons.some((r) => r.Code === 'TransactionConflict') },
    );
  } catch (err) {
    const reasons = cancellationReasonsOf(err);
    if (reasons && reasons[0]?.Code === 'ConditionalCheckFailed') {
      const refreshed = (
        await deps.doc.send(new GetCommand({ TableName: deps.config.pairingCodesTable, Key: { code: pairingCode } }))
      ).Item as PairingCodeItem | undefined;
      if (refreshed?.usedAt) {
        throw new ApiError(409, 'PAIRING_CODE_USED', 'This pairing code has already been used.');
      }
      throw new ApiError(410, 'PAIRING_CODE_EXPIRED', 'This pairing code has expired.');
    }
    throw err;
  }

  return jsonResponse(
    201,
    {
      caretakerId,
      deviceId,
      deviceToken: rawToken,
      tokenExpiresAt,
      deviceRefreshToken: refresh.token,
      deviceRefreshExpiresAt: refresh.expiresAt,
      shedId: codeItem.shedId,
      shedName: shed.shedName,
      rank: codeItem.rank,
      ...(codeItem.backupOrder !== undefined ? { backupOrder: codeItem.backupOrder } : {}),
    },
    requestId,
  );
}
