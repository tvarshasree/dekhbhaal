import { createSign } from 'node:crypto';
import { createRequire } from 'node:module';

export type PushResult =
  | { ok: true; messageId: string }
  | { ok: false; code: string; retryable: boolean; invalidToken?: boolean };

export interface PushSender {
  send(token: string, data: Record<string, string>): Promise<PushResult>;
}

interface ServiceAccount {
  project_id: string;
  client_email: string;
  private_key: string;
  token_uri?: string;
}

const SCOPE = 'https://www.googleapis.com/auth/firebase.messaging';
const DEFAULT_TOKEN_URI = 'https://oauth2.googleapis.com/token';
const base64Url = (value: string) => Buffer.from(value).toString('base64url');

/**
 * FCM HTTP v1 sender. The service-account key is loaded on first use, kept in memory only,
 * and never logged; errors carry a code, never a token or a response body.
 */
export class FcmSender implements PushSender {
  private account?: ServiceAccount;
  private access?: { token: string; expiresAtMs: number };

  constructor(
    private readonly loadServiceAccount: () => Promise<string>,
    private readonly fetchFn: typeof fetch = fetch,
    private readonly nowMs: () => number = Date.now,
  ) {}

  async send(token: string, data: Record<string, string>): Promise<PushResult> {
    let accessToken: string;
    try {
      this.account ??= JSON.parse(await this.loadServiceAccount()) as ServiceAccount;
      accessToken = await this.accessToken(this.account);
    } catch {
      return { ok: false, code: 'FCM_NOT_CONFIGURED', retryable: false };
    }
    try {
      const res = await this.fetchFn(
        `https://fcm.googleapis.com/v1/projects/${this.account.project_id}/messages:send`,
        {
          method: 'POST',
          headers: { authorization: `Bearer ${accessToken}`, 'content-type': 'application/json' },
          body: JSON.stringify({ message: { token, data, android: { priority: 'HIGH', ttl: '3600s' } } }),
          signal: AbortSignal.timeout(10_000),
        },
      );
      if (res.ok) {
        const body = (await res.json()) as { name?: string };
        return { ok: true, messageId: body.name ?? '' };
      }
      return {
        ok: false,
        code: `FCM_HTTP_${res.status}`,
        retryable: res.status === 429 || res.status >= 500,
        ...(res.status === 404 ? { invalidToken: true } : {}),
      };
    } catch {
      return { ok: false, code: 'FCM_UNREACHABLE', retryable: true };
    }
  }

  private async accessToken(account: ServiceAccount): Promise<string> {
    if (this.access && this.access.expiresAtMs - 60_000 > this.nowMs()) return this.access.token;
    const uri = account.token_uri ?? DEFAULT_TOKEN_URI;
    const iat = Math.floor(this.nowMs() / 1000);
    const unsigned = `${base64Url(JSON.stringify({ alg: 'RS256', typ: 'JWT' }))}.${base64Url(
      JSON.stringify({ iss: account.client_email, scope: SCOPE, aud: uri, iat, exp: iat + 3600 }),
    )}`;
    const signature = createSign('RSA-SHA256').update(unsigned).sign(account.private_key).toString('base64url');
    const res = await this.fetchFn(uri, {
      method: 'POST',
      headers: { 'content-type': 'application/x-www-form-urlencoded' },
      body: new URLSearchParams({
        grant_type: 'urn:ietf:params:oauth:grant-type:jwt-bearer',
        assertion: `${unsigned}.${signature}`,
      }).toString(),
      signal: AbortSignal.timeout(10_000),
    });
    if (!res.ok) throw new Error('FCM token exchange failed');
    const body = (await res.json()) as { access_token: string; expires_in: number };
    this.access = { token: body.access_token, expiresAtMs: this.nowMs() + body.expires_in * 1000 };
    return body.access_token;
  }
}

/**
 * Reads the key from an SSM SecureString. Uses the SDK client that ships with the Lambda
 * Node.js runtime (require, because ESM imports do not search it). NOT VERIFIED on AWS.
 */
export function ssmServiceAccountLoader(parameterName: string): () => Promise<string> {
  return async () => {
    const sdk = createRequire(import.meta.url)('@aws-sdk/client-ssm') as {
      SSMClient: new (config: object) => { send(command: unknown): Promise<{ Parameter?: { Value?: string } }> };
      GetParameterCommand: new (input: object) => unknown;
    };
    const res = await new sdk.SSMClient({}).send(
      new sdk.GetParameterCommand({ Name: parameterName, WithDecryption: true }),
    );
    if (!res.Parameter?.Value) throw new Error('FCM parameter is empty');
    return res.Parameter.Value;
  };
}
