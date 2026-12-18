import { hmacSign, hmacVerify } from './crypto';
import { ApiError } from './errors';

export const PAGE_TOKEN_TTL_SECONDS = 24 * 60 * 60;
export const SHED_CHANGES_RETENTION_SECONDS = 30 * 24 * 60 * 60;

export interface SignedPageTokenPayload {
  v: 1;
  shedId: string;
  lek: Record<string, unknown>;
  exp: number;
}

export interface SignedSyncCursorPayload {
  v: 1;
  shedId: string;
  seq: number;
}

function encodeEnvelope(payload: unknown, secret: string): string {
  const body = Buffer.from(JSON.stringify(payload), 'utf8').toString('base64url');
  const sig = hmacSign(body, secret);
  return `${body}.${sig}`;
}

function decodeEnvelope<T>(token: string, secret: string): T {
  const parts = token.split('.');
  if (parts.length !== 2 || !parts[0] || !parts[1]) {
    throw new ApiError(400, 'VALIDATION_FAILED', 'Malformed cursor or pageToken.');
  }
  const [body, sig] = parts;
  if (!hmacVerify(body, sig, secret)) {
    throw new ApiError(400, 'VALIDATION_FAILED', 'Invalid cursor or pageToken signature.');
  }
  try {
    return JSON.parse(Buffer.from(body, 'base64url').toString('utf8')) as T;
  } catch {
    throw new ApiError(400, 'VALIDATION_FAILED', 'Unreadable cursor or pageToken payload.');
  }
}

export function signPageToken(
  shedId: string,
  lek: Record<string, unknown>,
  secret: string,
  nowEpoch: number = Math.floor(Date.now() / 1000),
): string {
  const payload: SignedPageTokenPayload = {
    v: 1,
    shedId,
    lek,
    exp: nowEpoch + PAGE_TOKEN_TTL_SECONDS,
  };
  return encodeEnvelope(payload, secret);
}

export function verifyPageToken(
  token: string,
  expectedShedId: string,
  secret: string,
  nowEpoch: number = Math.floor(Date.now() / 1000),
): Record<string, unknown> {
  const payload = decodeEnvelope<SignedPageTokenPayload>(token, secret);
  if (payload.v !== 1 || !payload.lek || typeof payload.exp !== 'number' || typeof payload.shedId !== 'string') {
    throw new ApiError(400, 'VALIDATION_FAILED', 'Invalid pageToken structure.');
  }
  if (payload.shedId !== expectedShedId) {
    throw new ApiError(403, 'NOT_A_MEMBER', 'pageToken belongs to a different shed.');
  }
  if (payload.exp <= nowEpoch) {
    throw new ApiError(400, 'VALIDATION_FAILED', 'pageToken expired.');
  }
  return payload.lek;
}

export function signSyncCursor(shedId: string, seq: number, secret: string): string {
  const payload: SignedSyncCursorPayload = { v: 1, shedId, seq };
  return encodeEnvelope(payload, secret);
}

export function verifySyncCursor(cursor: string, expectedShedId: string, secret: string): number {
  const payload = decodeEnvelope<SignedSyncCursorPayload>(cursor, secret);
  if (payload.v !== 1 || typeof payload.seq !== 'number' || !Number.isInteger(payload.seq) || payload.seq < 0) {
    throw new ApiError(400, 'VALIDATION_FAILED', 'Invalid sync cursor.');
  }
  if (payload.shedId !== expectedShedId) {
    throw new ApiError(403, 'NOT_A_MEMBER', 'Sync cursor belongs to a different shed.');
  }
  return payload.seq;
}
