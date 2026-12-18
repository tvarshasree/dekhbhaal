import { createHash, createHmac, randomBytes, randomInt, randomUUID, timingSafeEqual } from 'node:crypto';

export function newId(prefix: string): string {
  return `${prefix}-${randomUUID()}`;
}

export function newBearerToken(): string {
  return randomBytes(32).toString('base64url');
}

export function newPairingCode(): string {
  return String(randomInt(0, 1_000_000)).padStart(6, '0');
}

export function sha256Hex(input: string): string {
  return createHash('sha256').update(input, 'utf8').digest('hex');
}

export function timingSafeEqualHex(aHex: string, bHex: string): boolean {
  if (aHex.length !== bHex.length) return false;
  const a = Buffer.from(aHex, 'hex');
  const b = Buffer.from(bHex, 'hex');
  if (a.length !== b.length || a.length === 0) return false;
  return timingSafeEqual(a, b);
}

export function hmacSign(payloadB64Url: string, secret: string): string {
  return createHmac('sha256', secret).update(payloadB64Url, 'utf8').digest('base64url');
}

export function hmacVerify(payloadB64Url: string, signatureB64Url: string, secret: string): boolean {
  const expected = hmacSign(payloadB64Url, secret);
  const a = Buffer.from(expected, 'utf8');
  const b = Buffer.from(signatureB64Url, 'utf8');
  if (a.length !== b.length) return false;
  return timingSafeEqual(a, b);
}
