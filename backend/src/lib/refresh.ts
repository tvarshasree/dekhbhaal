import { newBearerToken, sha256Hex } from './crypto';

export const DEVICE_REFRESH_LIFETIME_SECONDS = 90 * 24 * 60 * 60;
export const OWNER_REFRESH_LIFETIME_SECONDS = 30 * 24 * 60 * 60;

/** `<credentialId>.<secret>`: the id is not secret and lets the record be read by primary key. */
const REFRESH_TOKEN_PATTERN = /^([do]-[0-9a-f-]{36})\.([A-Za-z0-9_-]{43})$/;

export function parseRefreshToken(token: string): { credentialId: string; secret: string } | undefined {
  const match = REFRESH_TOKEN_PATTERN.exec(token);
  return match ? { credentialId: match[1], secret: match[2] } : undefined;
}

/** Issues a refresh credential; only `hash` and `expiresAtEpoch` are stored server-side. */
export function issueRefreshToken(credentialId: string, nowEpoch: number, lifetimeSeconds: number) {
  const secret = newBearerToken();
  const expiresAtEpoch = nowEpoch + lifetimeSeconds;
  return {
    token: `${credentialId}.${secret}`,
    hash: sha256Hex(secret),
    expiresAtEpoch,
    expiresAt: new Date(expiresAtEpoch * 1000).toISOString(),
  };
}
