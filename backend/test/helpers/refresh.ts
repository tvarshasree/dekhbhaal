import { newBearerToken, sha256Hex } from '../../src/lib/crypto';
import type { TestEnv } from './ddbTestEnv';

/** Behaves like the phone: generates the next secret itself and sends only its hash. */
export function nextRefresh(current: string): { token: string; hash: string } {
  const secret = newBearerToken();
  return { token: `${current.split('.')[0]}.${secret}`, hash: sha256Hex(secret) };
}

export async function callRefresh(env: TestEnv, refreshToken: string, next = nextRefresh(refreshToken)) {
  const res = await env.callApi({
    method: 'POST',
    path: '/v1/devices/refresh',
    useGatewayAuthorizer: false,
    body: { refreshToken, nextRefreshTokenHash: next.hash },
  });
  return { ...res, nextToken: next.token };
}
