import { GetCommand } from '@aws-sdk/lib-dynamodb';
import { afterAll, beforeAll, describe, expect, it } from 'vitest';
import { createTestEnv, type TestEnv } from './helpers/ddbTestEnv';

describe('caretaker token and preferences', () => {
  let env: TestEnv;
  let shed: Record<string, string>;
  let caretaker: Record<string, string>;
  let other: Record<string, string>;

  const join = async (rank: 'PRIMARY' | 'BACKUP') => {
    const pairing = await env.callApi({
      method: 'POST',
      path: `/v1/sheds/${shed.shedId}/pairing-code`,
      headers: { Authorization: `Bearer ${shed.ownerToken}` },
      body: { rank, ...(rank === 'BACKUP' ? { backupOrder: 1 } : {}) },
    });
    const joined = await env.callApi({
      method: 'POST',
      path: '/v1/caretakers/join',
      body: { pairingCode: pairing.body.code, name: rank, language: 'hi' },
    });
    return joined.body as Record<string, string>;
  };

  beforeAll(async () => {
    env = await createTestEnv();
    shed = (
      await env.callApi({
        method: 'POST',
        path: '/v1/setup/shed',
        body: { farmName: 'F', shedName: 'S', ownerName: 'O', language: 'en' },
      })
    ).body as Record<string, string>;
    caretaker = await join('PRIMARY');
    other = await join('BACKUP');
  });

  afterAll(async () => {
    await env.cleanup();
  });

  const call = (method: string, path: string, token: string | undefined, body: unknown) =>
    env.callApi({ method, path, headers: token ? { Authorization: `Bearer ${token}` } : {}, body });

  const prefsPath = (id: string) => `/v1/caretakers/${id}/preferences`;
  const prefs = { soundMode: 'CUSTOM', vibration: false, notificationsEnabled: false };

  it('stores the push token on the caretaker device only', async () => {
    const res = await call('POST', '/v1/devices/register-token', caretaker.deviceToken, { fcmToken: 'fcm-1' });
    expect(res.statusCode).toBe(200);
    const row = (
      await env.doc.send(
        new GetCommand({ TableName: env.config.devicesTable, Key: { deviceId: caretaker.deviceId } }),
      )
    ).Item!;
    expect(row.fcmToken).toBe('fcm-1');
    expect(env.logs.join('\n')).not.toContain('fcm-1');

    for (const token of [shed.deviceToken, shed.ownerToken]) {
      expect((await call('POST', '/v1/devices/register-token', token, { fcmToken: 'x' })).statusCode).toBe(403);
    }
    expect((await call('POST', '/v1/devices/register-token', undefined, { fcmToken: 'x' })).statusCode).toBe(401);
  });

  it('lets a caretaker change only their own preferences', async () => {
    const res = await call('PATCH', prefsPath(caretaker.caretakerId), caretaker.deviceToken, prefs);
    expect(res.statusCode).toBe(200);
    const user = (
      await env.doc.send(
        new GetCommand({ TableName: env.config.usersTable, Key: { userId: caretaker.caretakerId } }),
      )
    ).Item!;
    expect(user.notificationPrefs).toEqual({ soundMode: 'CUSTOM', vibration: false });
    expect(user.notificationsEnabled).toBe(false);

    for (const token of [other.deviceToken, shed.deviceToken, shed.ownerToken]) {
      expect((await call('PATCH', prefsPath(caretaker.caretakerId), token, prefs)).statusCode).toBe(403);
    }
    expect((await call('PATCH', prefsPath(caretaker.caretakerId), undefined, prefs)).statusCode).toBe(401);
  });

  it('rejects SMS, email and unsupported values', async () => {
    for (const body of [{ ...prefs, sms: true }, { ...prefs, email: true }, { ...prefs, soundMode: 'SIREN' }]) {
      const res = await call('PATCH', prefsPath(caretaker.caretakerId), caretaker.deviceToken, body);
      expect(res.statusCode).toBe(400);
    }
  });
});
