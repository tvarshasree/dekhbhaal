import type { APIGatewayProxyEventV2 } from 'aws-lambda';
import { ApiError } from './errors';

export const MAX_BODY_BYTES = 64 * 1024;
export const MAX_BATCH_EVENTS = 50;

export const ALLOWED_LANGUAGES = new Set(['en', 'hi']);
export const ALLOWED_EVENT_TYPES = new Set([
  'POSSIBLE_POWER_INTERRUPTION',
  'CHARGING_RESUMED',
  'MONITORING_STARTED',
  'MONITORING_STOPPED',
]);
export const ALLOWED_PLUG_TYPES = new Set(['AC', 'USB', 'WIRELESS', 'DOCK', 'NONE', 'UNKNOWN']);

export function parseJsonBody<T extends Record<string, unknown>>(event: APIGatewayProxyEventV2): T {
  const raw = event.body ?? '';
  const decoded = event.isBase64Encoded ? Buffer.from(raw, 'base64').toString('utf8') : raw;
  if (Buffer.byteLength(decoded, 'utf8') > MAX_BODY_BYTES) {
    throw new ApiError(413, 'PAYLOAD_TOO_LARGE', 'Request body exceeds 64 KB limit.');
  }
  if (!decoded.trim()) {
    throw new ApiError(400, 'VALIDATION_FAILED', 'Request body must be non-empty JSON.');
  }
  try {
    const parsed = JSON.parse(decoded);
    if (typeof parsed !== 'object' || parsed === null || Array.isArray(parsed)) {
      throw new ApiError(400, 'VALIDATION_FAILED', 'Request body must be a JSON object.');
    }
    return parsed as T;
  } catch (err) {
    if (err instanceof ApiError) throw err;
    throw new ApiError(400, 'VALIDATION_FAILED', 'Malformed JSON body.');
  }
}

export function requireNonEmptyString(value: unknown, field: string, maxLen = 128): string {
  if (typeof value !== 'string' || value.trim().length === 0 || value.length > maxLen) {
    throw new ApiError(400, 'VALIDATION_FAILED', `Field '${field}' must be a non-empty string.`, false, { field });
  }
  return value.trim();
}

export function optionalString(value: unknown, field: string, maxLen = 256): string | undefined {
  if (value === undefined || value === null) return undefined;
  if (typeof value !== 'string' || value.trim().length === 0 || value.length > maxLen) {
    throw new ApiError(400, 'VALIDATION_FAILED', `Field '${field}' must be a valid string.`, false, { field });
  }
  return value.trim();
}

export function requireIsoTimestamp(value: unknown, field: string): string {
  const str = requireNonEmptyString(value, field, 64);
  const parsed = Date.parse(str);
  if (Number.isNaN(parsed)) {
    throw new ApiError(400, 'VALIDATION_FAILED', `Field '${field}' must be an ISO-8601 timestamp.`, false, { field });
  }
  return str;
}

export function headerOf(headers: Record<string, string | undefined> | undefined, name: string): string | undefined {
  if (!headers) return undefined;
  const lower = name.toLowerCase();
  for (const [k, v] of Object.entries(headers)) {
    if (k.toLowerCase() === lower) return v;
  }
  return undefined;
}
