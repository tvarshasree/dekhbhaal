import { GetCommand, UpdateCommand } from '@aws-sdk/lib-dynamodb';
import { afterAll, beforeAll, describe, expect, it } from 'vitest';
import { authenticateBearer } from '../src/handlers/authorizer';
import { sha256Hex } from '../src/lib/crypto';
import { DEVICE_REFRESH_LIFETIME_SECONDS, OWNER_REFRESH_LIFETIME_SECONDS } from '../src/lib/refresh';
import { TOKEN_LIFETIME_MS } from '../src/routes/setup';
import { createTestEnv, type TestEnv } from './helpers/ddbTestEnv';
import { callRefresh, nextRefresh } from './helpers/refresh';

describe('refresh credential', () => {
  let env: TestEnv;

  beforeAll(async () => {
    env = await createTestEnv();
  });

  afterAll(async () => {
    await env.cleanup();
  });

  const setupShed = async (extra: { key?: string; recoverySecret?: string } = {}) =>
    (
      await env.callApi({
        method: 'POST',
        path: '/v1/setup/shed',
        headers: extra.key ? { 'Idempotency-Key': extra.key } : {},
        body: {
          farmName: 'F',
          shedName: 'S',
          ownerName: 'O',
          language: 'en',
          ...(extra.recoverySecret ? { recoverySecret: extra.recoverySecret } : {}),
        },
      })
    ).body as Record<string, string>;

  const deviceRow = async (deviceId: string) =>
    (await env.doc.send(new GetCommand({ TableName: env.config.devicesTable, Key: { deviceId } }))).Item!;

  const auth = (token: string) =>
    authenticateBearer(`Bearer ${token}`, { doc: env.doc, config: env.config, nowMs: () => env.nowMs });

  const code = (res: { body: Record<string, unknown> }) => (res.body.error as { code: string }).code;

  it('stores only hashes and rotates the credential on every use', async () => {
    const shed = await setupShed();
    const row = await deviceRow(shed.deviceId);
    expect(row.refreshTokenHash).toBe(sha256Hex(shed.deviceRefreshToken.split('.')[1]));
    expect(JSON.stringify(row)).not.toContain(shed.deviceRefreshToken.split('.')[1]);

    const first = await callRefresh(env, shed.deviceRefreshToken);
    expect(first.statusCode).toBe(200);
    expect(first.body.ownerToken).toBeUndefined();

    const reused = await callRefresh(env, shed.deviceRefreshToken);
    expect(reused.statusCode).toBe(401);
    expect(code(reused)).toBe('REFRESH_TOKEN_INVALID');
    expect(env.logs.join('\n')).toContain('refresh_token_reused');

    // Reuse is rejected without revoking: the current credential keeps working.
    expect((await callRefresh(env, first.nextToken)).statusCode).toBe(200);

    const logText = env.logs.join('\n');
    expect(logText).not.toContain(shed.deviceRefreshToken.split('.')[1]);
    expect(logText).not.toContain(first.nextToken.split('.')[1]);
  });

  it('cannot be used with an access token, and still works after the access token expires', async () => {
    const shed = await setupShed();
    const start = env.nowMs;
    env.setNowMs(start + TOKEN_LIFETIME_MS + 1000);

    const withAccess = await env.callApi({
      method: 'POST',
      path: '/v1/devices/refresh',
      headers: { Authorization: `Bearer ${shed.deviceToken}` },
      body: {},
    });
    expect(withAccess.statusCode).toBe(400);
    expect((await callRefresh(env, shed.deviceToken)).statusCode).toBe(401);

    const ok = await callRefresh(env, shed.deviceRefreshToken);
    expect(ok.statusCode).toBe(200);
    await expect(auth(ok.body.deviceToken as string)).resolves.toMatchObject({ tokenScope: 'SHED_DEVICE' });
    // The expired access token is not revived by the in-flight grace period.
    await expect(auth(shed.deviceToken)).rejects.toMatchObject({ statusCode: 401, code: 'UNAUTHENTICATED' });
    env.setNowMs(start);
  });

  it('rejects expired, revoked and malformed credentials, keeping device and owner independent', async () => {
    const shed = await setupShed();
    const start = env.nowMs;

    for (const bad of ['nonsense', `${shed.deviceId}.short`, nextRefresh(shed.deviceRefreshToken).token]) {
      expect(code(await callRefresh(env, bad, nextRefresh(shed.deviceRefreshToken)))).toBe('REFRESH_TOKEN_INVALID');
    }

    env.setNowMs(start + (OWNER_REFRESH_LIFETIME_SECONDS + 1) * 1000);
    expect(code(await callRefresh(env, shed.ownerRefreshToken))).toBe('REFRESH_TOKEN_EXPIRED');
    expect((await callRefresh(env, shed.deviceRefreshToken)).statusCode).toBe(200);
    env.setNowMs(start + (DEVICE_REFRESH_LIFETIME_SECONDS * 2 + 1) * 1000);

    env.setNowMs(start);
    const other = await setupShed();
    await env.doc.send(
      new UpdateCommand({
        TableName: env.config.devicesTable,
        Key: { deviceId: other.deviceId },
        UpdateExpression: 'SET revokedAt = :r',
        ExpressionAttributeValues: { ':r': new Date(env.nowMs).toISOString() },
      }),
    );
    expect(code(await callRefresh(env, other.deviceRefreshToken))).toBe('TOKEN_REVOKED');
    await expect(auth(other.deviceToken)).rejects.toMatchObject({ code: 'TOKEN_REVOKED' });
    expect((await callRefresh(env, other.ownerRefreshToken)).statusCode).toBe(200);
  });

  it('lets exactly one of two simultaneous refreshes win', async () => {
    const shed = await setupShed();
    const results = await Promise.all([
      callRefresh(env, shed.deviceRefreshToken),
      callRefresh(env, shed.deviceRefreshToken),
    ]);
    expect(results.map((r) => r.statusCode).sort()).toEqual([200, 401]);
  });

  it('issues fresh credentials on setup recovery and caretaker join', async () => {
    const extra = { key: 'refresh-recovery-key-1', recoverySecret: 'refresh-recovery-secret-123' };
    const first = await setupShed(extra);
    const recovered = await setupShed(extra);
    expect(code(await callRefresh(env, first.deviceRefreshToken))).toBe('REFRESH_TOKEN_INVALID');
    expect((await callRefresh(env, recovered.deviceRefreshToken)).statusCode).toBe(200);
    expect((await callRefresh(env, recovered.ownerRefreshToken)).statusCode).toBe(200);

    const pairing = await env.callApi({
      method: 'POST',
      path: `/v1/sheds/${recovered.shedId}/pairing-code`,
      headers: { Authorization: `Bearer ${(await setupShed(extra)).ownerToken}` },
      useGatewayAuthorizer: true,
      body: { rank: 'PRIMARY' },
    });
    const joined = await env.callApi({
      method: 'POST',
      path: '/v1/caretakers/join',
      body: { pairingCode: pairing.body.code, name: 'C', language: 'en' },
    });
    expect((await callRefresh(env, joined.body.deviceRefreshToken as string)).statusCode).toBe(200);
  });
});
