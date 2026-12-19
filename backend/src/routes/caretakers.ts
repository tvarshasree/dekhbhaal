import { UpdateCommand, type DynamoDBDocumentClient } from '@aws-sdk/lib-dynamodb';
import type { APIGatewayProxyEventV2, APIGatewayProxyStructuredResultV2 } from 'aws-lambda';
import type { AuthContext } from '../lib/authz';
import type { BackendConfig } from '../lib/config';
import { ApiError, jsonResponse } from '../lib/errors';
import { parseJsonBody, requireNonEmptyString } from '../lib/validation';

export interface CaretakerDeps {
  doc: DynamoDBDocumentClient;
  config: BackendConfig;
}

const SOUND_MODES = new Set(['DEFAULT', 'CUSTOM']);
const PREFERENCE_FIELDS = new Set(['soundMode', 'vibration', 'notificationsEnabled']);

function requireCaretaker(auth: AuthContext): void {
  if (auth.tokenScope !== 'CARETAKER' || auth.userRole !== 'CARETAKER') {
    throw new ApiError(403, 'FORBIDDEN_ROLE', 'Only a caretaker phone can perform this action.');
  }
}

function requireBoolean(value: unknown, field: string): boolean {
  if (typeof value !== 'boolean') {
    throw new ApiError(400, 'VALIDATION_FAILED', `Field '${field}' must be true or false.`, false, { field });
  }
  return value;
}

export async function handleRegisterToken(
  event: APIGatewayProxyEventV2,
  auth: AuthContext,
  requestId: string,
  deps: CaretakerDeps,
): Promise<APIGatewayProxyStructuredResultV2> {
  requireCaretaker(auth);
  const fcmToken = requireNonEmptyString(parseJsonBody(event).fcmToken, 'fcmToken', 512);
  await deps.doc.send(
    new UpdateCommand({
      TableName: deps.config.devicesTable,
      Key: { deviceId: auth.deviceId },
      UpdateExpression: 'SET fcmToken = :t',
      ConditionExpression: 'attribute_exists(deviceId) AND attribute_not_exists(revokedAt)',
      ExpressionAttributeValues: { ':t': fcmToken },
    }),
  );
  return jsonResponse(200, { registered: true }, requestId);
}

export async function handleCaretakerPreferences(
  event: APIGatewayProxyEventV2,
  caretakerId: string,
  auth: AuthContext,
  requestId: string,
  deps: CaretakerDeps,
): Promise<APIGatewayProxyStructuredResultV2> {
  requireCaretaker(auth);
  if (auth.userId !== caretakerId) {
    throw new ApiError(403, 'FORBIDDEN_ROLE', 'A caretaker can change only their own preferences.');
  }
  const body = parseJsonBody(event);
  if ('sms' in body || 'email' in body) {
    throw new ApiError(400, 'VALIDATION_FAILED', 'SMS and email alerts are not available.');
  }
  const unknown = Object.keys(body).find((key) => !PREFERENCE_FIELDS.has(key));
  if (unknown) {
    throw new ApiError(400, 'VALIDATION_FAILED', 'Unknown preference.', false, { field: unknown });
  }
  const soundMode = requireNonEmptyString(body.soundMode, 'soundMode', 16);
  if (!SOUND_MODES.has(soundMode)) {
    throw new ApiError(400, 'VALIDATION_FAILED', 'Unsupported sound.', false, { field: 'soundMode' });
  }
  const notificationPrefs = { soundMode, vibration: requireBoolean(body.vibration, 'vibration') };
  const notificationsEnabled = requireBoolean(body.notificationsEnabled, 'notificationsEnabled');

  await deps.doc.send(
    new UpdateCommand({
      TableName: deps.config.usersTable,
      Key: { userId: caretakerId },
      UpdateExpression: 'SET notificationPrefs = :p, notificationsEnabled = :n',
      ConditionExpression: 'attribute_exists(userId)',
      ExpressionAttributeValues: { ':p': notificationPrefs, ':n': notificationsEnabled },
    }),
  );
  return jsonResponse(200, { notificationPrefs, notificationsEnabled }, requestId);
}
