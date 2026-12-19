import { generateKeyPairSync } from 'node:crypto';
import { GetCommand, QueryCommand, UpdateCommand } from '@aws-sdk/lib-dynamodb';
import { afterAll, beforeAll, describe, expect, it } from 'vitest';
import type { AlertTickPayload } from '../src/lib/alertClients';
import { FcmSender, type PushResult } from '../src/lib/push';
import { runStep, sendIncidentUpdate, sendTestAlerts, type AlertDeps } from '../src/lib/runStep';
import { createTestEnv, type TestEnv } from './helpers/ddbTestEnv';
import { routeApiEvent } from '../src/handlers/api';

describe('alert delivery', () => {
  let env: TestEnv;
  let shed: Record<string, string>;
  const sent: Array<{ token: string; data: Record<string, string> }> = [];
  const scheduled: Array<{ stepIndex: number; atMs: number }> = [];
  let result: PushResult = { ok: true, messageId: 'm-1' };

  const deps = (): AlertDeps => ({
    doc: env.doc,
    config: env.config,
    logger: env.logger,
    nowMs: () => env.nowMs,
    sender: {
      send: async (token, data) => {
        sent.push({ token, data });
        return result;
      },
    },
    scheduler: { schedule: async (_id, stepIndex, atMs) => void scheduled.push({ stepIndex, atMs }) },
  });

  const auth = (token: string) => ({ Authorization: `Bearer ${token}` });

  const join = async (rank: 'PRIMARY' | 'BACKUP', fcmToken: string) => {
    const code = await env.callApi({
      method: 'POST',
      path: `/v1/sheds/${shed.shedId}/pairing-code`,
      headers: auth(shed.ownerToken),
      body: { rank, ...(rank === 'BACKUP' ? { backupOrder: 1 } : {}) },
    });
    const joined = await env.callApi({
      method: 'POST',
      path: '/v1/caretakers/join',
      body: { pairingCode: code.body.code, name: rank, language: 'en', fcmToken },
    });
    return joined.body as Record<string, string>;
  };

  const openIncident = async (incidentId: string) => {
    const res = await env.callApi({
      method: 'POST',
      path: `/v1/sheds/${shed.shedId}/events/batch`,
      headers: auth(shed.deviceToken),
      body: {
        events: [
          {
            eventId: `e-${incidentId}`,
            type: 'POSSIBLE_POWER_INTERRUPTION',
            incidentId,
            occurredAt: new Date(env.nowMs).toISOString(),
          },
        ],
      },
    });
    expect(res.statusCode).toBe(200);
  };

  const incident = async (incidentId: string) =>
    (await env.doc.send(new GetCommand({ TableName: env.config.incidentsTable, Key: { incidentId } }))).Item!;

  const attempts = async (incidentId: string) =>
    (
      await env.doc.send(
        new QueryCommand({
          TableName: env.config.notificationAttemptsTable,
          KeyConditionExpression: 'incidentId = :i',
          ExpressionAttributeValues: { ':i': incidentId },
        }),
      )
    ).Items!;

  beforeAll(async () => {
    env = await createTestEnv();
    shed = (
      await env.callApi({
        method: 'POST',
        path: '/v1/setup/shed',
        body: { farmName: 'F', shedName: 'North', ownerName: 'O', language: 'en' },
      })
    ).body as Record<string, string>;
    await join('PRIMARY', 'token-primary');
    await join('BACKUP', 'token-backup');
  });

  afterAll(async () => {
    await env.cleanup();
  });

  it('sends the first step once even when the stream record arrives twice', async () => {
    sent.length = 0;
    scheduled.length = 0;
    result = { ok: true, messageId: 'm-1' };
    await openIncident('inc-1');

    const outcomes = await Promise.all([runStep('inc-1', 0, deps()), runStep('inc-1', 0, deps())]);
    expect(outcomes.sort()).toEqual(['sent', 'skipped']);
    expect(await runStep('inc-1', 0, deps())).toBe('skipped');

    expect(sent).toHaveLength(1);
    expect(sent[0].token).toBe('token-primary');
    expect(sent[0].data.shedName).toBe('North');
    expect((await attempts('inc-1')).map((a) => a.status)).toEqual(['SENT']);
    expect((await incident('inc-1')).state).toBe('ALERT_REQUESTED');
    expect(scheduled.map((s) => s.stepIndex)).toEqual([1]);

    expect(await runStep('inc-1', 1, deps())).toBe('sent');
    expect(sent[1].token).toBe('token-backup');
    expect((await incident('inc-1')).state).toBe('ESCALATED');
    expect(env.logs.join('\n')).not.toContain('token-primary');
  });

  it('records a total failure and recovers when a later step is accepted', async () => {
    sent.length = 0;
    result = { ok: false, code: 'FCM_HTTP_503', retryable: true };
    await openIncident('inc-2');

    expect(await runStep('inc-2', 0, deps())).toBe('failed');
    expect((await incident('inc-2')).state).toBe('ALERT_FAILED');

    result = { ok: true, messageId: 'm-2' };
    await runStep('inc-2', 2, deps());
    expect(sent).toHaveLength(1); // step 2 is not due before step 1
    await runStep('inc-2', 1, deps());
    expect((await incident('inc-2')).state).toBe('ESCALATED');
  });

  it('sends nothing for an acknowledged incident', async () => {
    sent.length = 0;
    await openIncident('inc-3');
    await env.doc.send(
      new UpdateCommand({
        TableName: env.config.incidentsTable,
        Key: { incidentId: 'inc-3' },
        UpdateExpression: 'SET ackAt = :now',
        ExpressionAttributeValues: { ':now': new Date(env.nowMs).toISOString() },
      }),
    );
    expect(await runStep('inc-3', 0, deps())).toBe('skipped');
    expect(sent).toHaveLength(0);
  });

  it('accepts a test alert from a shed member and sends it once', async () => {
    const invoked: AlertTickPayload[] = [];
    const post = (token: string) =>
      routeApiEvent(
        {
          rawPath: `/v1/sheds/${shed.shedId}/test-alert`,
          headers: auth(token),
          requestContext: { requestId: 'r', http: { method: 'POST', sourceIp: '127.0.0.1' } },
        } as never,
        {
          doc: env.doc,
          config: env.config,
          logger: env.logger,
          nowMs: () => env.nowMs,
          alerts: { invoke: async (p) => void invoked.push(p) },
        },
      );

    expect((await post('unknown')).statusCode).toBe(401);
    expect((await post(shed.ownerToken)).statusCode).toBe(202);

    sent.length = 0;
    result = { ok: true, messageId: 'm-3' };
    const payload = invoked[0] as { kind: 'test'; testId: string };
    await sendTestAlerts(payload.testId, deps());
    await sendTestAlerts(payload.testId, deps());
    expect(sent.map((s) => s.data.attemptType)).toEqual(['TEST', 'TEST']);
  });

  it('lets the first caretaker to acknowledge stop the escalation', async () => {
    result = { ok: true, messageId: 'm-4' };
    await openIncident('inc-ack');
    await runStep('inc-ack', 0, deps());

    const invoked: AlertTickPayload[] = [];
    const ack = async (token: string) => {
      const res = await routeApiEvent(
        {
          rawPath: '/v1/incidents/inc-ack/acknowledge',
          headers: auth(token),
          requestContext: { requestId: 'r', http: { method: 'POST', sourceIp: '127.0.0.1' } },
        } as never,
        {
          doc: env.doc,
          config: env.config,
          logger: env.logger,
          nowMs: () => env.nowMs,
          alerts: { invoke: async (p) => void invoked.push(p) },
        },
      );
      return { status: res.statusCode, body: JSON.parse(res.body!) };
    };
    const carer = await join('PRIMARY', 'token-ack');

    expect((await ack(shed.deviceToken)).status).toBe(403);
    expect((await ack(carer.deviceToken)).body).toMatchObject({ state: 'ACKNOWLEDGED', effective: true });
    expect((await ack(carer.deviceToken)).body).toMatchObject({ effective: false });
    expect(invoked).toEqual([{ kind: 'update', incidentId: 'inc-ack' }]);

    sent.length = 0;
    expect(await runStep('inc-ack', 1, deps())).toBe('skipped');
    expect(sent).toHaveLength(0);
    await sendIncidentUpdate('inc-ack', deps());
    expect(sent.map((s) => s.data.type)).toEqual(['INCIDENT_UPDATE']);
  });

  it('signs an FCM request and marks an unregistered token', async () => {
    const { privateKey } = generateKeyPairSync('rsa', { modulusLength: 2048 });
    const account = JSON.stringify({
      project_id: 'p',
      client_email: 'a@p.example',
      private_key: privateKey.export({ type: 'pkcs8', format: 'pem' }),
    });
    const urls: string[] = [];
    const sender = new FcmSender(
      async () => account,
      (async (url: string) => {
        urls.push(url);
        return url.includes('oauth2')
          ? new Response(JSON.stringify({ access_token: 'at', expires_in: 3600 }))
          : new Response('{}', { status: 404 });
      }) as typeof fetch,
    );
    expect(await sender.send('t', {})).toEqual({
      ok: false,
      code: 'FCM_HTTP_404',
      retryable: false,
      invalidToken: true,
    });
    expect(urls[1]).toBe('https://fcm.googleapis.com/v1/projects/p/messages:send');

    const unconfigured = new FcmSender(async () => {
      throw new Error('no parameter');
    });
    expect(await unconfigured.send('t', {})).toMatchObject({ code: 'FCM_NOT_CONFIGURED' });
  });
});
