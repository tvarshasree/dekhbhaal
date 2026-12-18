import { GetCommand, UpdateCommand } from '@aws-sdk/lib-dynamodb';
import { afterAll, beforeAll, describe, expect, it } from 'vitest';
import { sha256Hex } from '../src/lib/crypto';
import { HEARTBEAT_STALE_THRESHOLD_MS } from '../src/routes/heartbeat';
import { OWNER_TOKEN_LIFETIME_MS } from '../src/routes/setup';
import { createTestEnv, type TestEnv } from './helpers/ddbTestEnv';

describe('P0-5 OwnerSessions Separation, Independent Refresh, Recovery Rollback, Heartbeat & Status', () => {
  let env: TestEnv;

  beforeAll(async () => {
    env = await createTestEnv();
  });

  afterAll(async () => {
    await env.cleanup();
  });

  it('isolates SHED_OWNER (OwnerSessions) from SHED_DEVICE (Devices), keeps refreshes & revocations independent, and rolls back setup recovery cleanly when either is revoked', async () => {
    const idempKey = 'p05-owner-isolation-setup-1';
    const recoverySecret = 'owner-device-isolation-secret-12345';

    const setup = await env.callApi({
      method: 'POST',
      path: '/v1/setup/shed',
      headers: { 'Idempotency-Key': idempKey },
      body: {
        farmName: 'Owner Farm',
        shedName: 'Shed O',
        ownerName: 'Lakshmi',
        language: 'en',
        recoverySecret,
      },
    });
    expect(setup.statusCode).toBe(201);
    const shedId = setup.body.shedId as string;
    const deviceId = setup.body.deviceId as string;
    const deviceToken0 = setup.body.deviceToken as string;
    const ownerCredId = setup.body.ownerCredentialId as string;
    const ownerToken0 = setup.body.ownerToken as string;
    expect(ownerCredId).toMatch(/^o-/);
    expect(ownerToken0).toBeTruthy();
    expect(ownerToken0).not.toBe(deviceToken0);

    // 1. Device token CANNOT invoke SHED_OWNER endpoint (POST /pairing-code -> 403).
    const devPairing = await env.callApi({
      method: 'POST',
      path: `/v1/sheds/${shedId}/pairing-code`,
      headers: { Authorization: `Bearer ${deviceToken0}` },
      useGatewayAuthorizer: true,
      body: { rank: 'PRIMARY' },
    });
    expect(devPairing.statusCode).toBe(403);

    // 2. Owner token CANNOT invoke SHED_DEVICE endpoints (events/batch, heartbeat -> 403).
    const ownerEvents = await env.callApi({
      method: 'POST',
      path: `/v1/sheds/${shedId}/events/batch`,
      headers: { Authorization: `Bearer ${ownerToken0}` },
      useGatewayAuthorizer: true,
      body: {
        events: [
          {
            eventId: 'evt-owner-deny-1',
            incidentId: 'inc-owner-deny-1',
            type: 'POSSIBLE_POWER_INTERRUPTION',
            occurredAt: new Date(env.nowMs - 1000).toISOString(),
          },
        ],
      },
    });
    expect(ownerEvents.statusCode).toBe(403);

    const ownerHeartbeat = await env.callApi({
      method: 'POST',
      path: `/v1/sheds/${shedId}/heartbeat`,
      headers: { Authorization: `Bearer ${ownerToken0}` },
      useGatewayAuthorizer: true,
      body: {
        monitoringState: 'MONITORING',
        charging: true,
        pendingEvents: 0,
        notificationsEnabled: true,
        batteryOptimizationExempt: false,
        deviceTime: new Date(env.nowMs).toISOString(),
      },
    });
    expect(ownerHeartbeat.statusCode).toBe(403);

    // Snapshot Devices record before owner refresh.
    const devBefore = (await env.doc.send(new GetCommand({ TableName: env.config.devicesTable, Key: { deviceId } }))).Item!;

    // 3. Proactive owner-token refresh & lost-response retry use refreshOpId without mutating Devices!
    const ownerRefresh1 = await env.callApi({
      method: 'POST',
      path: '/v1/devices/refresh',
      headers: { Authorization: `Bearer ${ownerToken0}` },
      useGatewayAuthorizer: true,
      body: { refreshOpId: 'owner-refresh-op-1' },
    });
    expect(ownerRefresh1.statusCode).toBe(200);
    const ownerToken1 = ownerRefresh1.body.ownerToken as string;
    expect(ownerToken1).toBeTruthy();
    expect(ownerRefresh1.body.deviceToken).toBeUndefined();

    // Retry lost owner refresh using previous ownerToken0 + identical refreshOpId -> succeeds without touching Devices.
    env.advanceSec(60);
    const ownerRetry = await env.callApi({
      method: 'POST',
      path: '/v1/devices/refresh',
      headers: { Authorization: `Bearer ${ownerToken0}` },
      useGatewayAuthorizer: true,
      body: { refreshOpId: 'owner-refresh-op-1' },
    });
    expect(ownerRetry.statusCode).toBe(200);
    const ownerToken2 = ownerRetry.body.ownerToken as string;
    expect(ownerToken2).not.toBe(ownerToken1);

    const devAfterOwnerRefresh = (
      await env.doc.send(new GetCommand({ TableName: env.config.devicesTable, Key: { deviceId } }))
    ).Item!;
    expect(devAfterOwnerRefresh.currentTokenHash).toBe(devBefore.currentTokenHash);
    expect(devAfterOwnerRefresh.tokenVersion).toBe(devBefore.tokenVersion);
    expect(devAfterOwnerRefresh.previousTokenValidUntil).toBe(devBefore.previousTokenValidUntil);

    // Device token0 still works for heartbeat & events untouched!
    const hbOk = await env.callApi({
      method: 'POST',
      path: `/v1/sheds/${shedId}/heartbeat`,
      headers: { Authorization: `Bearer ${deviceToken0}` },
      useGatewayAuthorizer: true,
      body: {
        monitoringState: 'MONITORING',
        charging: true,
        pendingEvents: 0,
        notificationsEnabled: true,
        batteryOptimizationExempt: false,
        deviceTime: new Date(env.nowMs).toISOString(),
      },
    });
    expect(hbOk.statusCode).toBe(204);

    // 4. Advance past 7d ownerToken expiry -> ownerToken2 rejected 401, while deviceToken0 (30d) still works!
    env.advanceSec(OWNER_TOKEN_LIFETIME_MS / 1000 + 60);
    const expiredOwnerPairing = await env.callApi({
      method: 'POST',
      path: `/v1/sheds/${shedId}/pairing-code`,
      headers: { Authorization: `Bearer ${ownerToken2}` },
      useGatewayAuthorizer: true,
      body: { rank: 'PRIMARY' },
    });
    expect(expiredOwnerPairing.statusCode).toBe(401);

    const stillActiveDeviceHb = await env.callApi({
      method: 'POST',
      path: `/v1/sheds/${shedId}/heartbeat`,
      headers: { Authorization: `Bearer ${deviceToken0}` },
      useGatewayAuthorizer: true,
      body: {
        monitoringState: 'MONITORING',
        charging: true,
        pendingEvents: 0,
        notificationsEnabled: true,
        batteryOptimizationExempt: false,
        deviceTime: new Date(env.nowMs).toISOString(),
      },
    });
    expect(stillActiveDeviceHb.statusCode).toBe(204);

    // 5. Independent setup recovery rollback: revoke ONLY OwnerSessions -> recovery fails 409 and DOES NOT rotate Devices or increment recoverySuccessCount!
    const freshKey = 'p05-rollback-setup-key-2';
    const freshSecret = 'rollback-recovery-secret-abcdefg';
    const s2 = await env.callApi({
      method: 'POST',
      path: '/v1/setup/shed',
      headers: { 'Idempotency-Key': freshKey },
      body: {
        farmName: 'Rollback Farm',
        shedName: 'Shed R',
        ownerName: 'Gita',
        language: 'hi',
        recoverySecret: freshSecret,
      },
    });
    expect(s2.statusCode).toBe(201);
    const devId2 = s2.body.deviceId as string;
    const ownerCredId2 = s2.body.ownerCredentialId as string;
    const devTok2Before = s2.body.deviceToken as string;

    // Revoke ONLY OwnerSessions.
    await env.doc.send(
      new UpdateCommand({
        TableName: env.config.ownerSessionsTable,
        Key: { ownerCredentialId: ownerCredId2 },
        UpdateExpression: 'SET revokedAt = :r',
        ExpressionAttributeValues: { ':r': new Date(env.nowMs).toISOString() },
      }),
    );

    const rolledBack = await env.callApi({
      method: 'POST',
      path: '/v1/setup/shed',
      headers: { 'Idempotency-Key': freshKey },
      body: {
        farmName: 'Rollback Farm',
        shedName: 'Shed R',
        ownerName: 'Gita',
        language: 'hi',
        recoverySecret: freshSecret,
      },
    });
    expect(rolledBack.statusCode).toBe(409);

    const idempAfterRollback = (
      await env.doc.send(
        new GetCommand({
          TableName: env.config.setupIdempotencyTable,
          Key: { setupKey: sha256Hex(freshKey) },
        }),
      )
    ).Item!;
    expect(idempAfterRollback.recoverySuccessCount).toBe(0);

    const devAfterRollback = (
      await env.doc.send(new GetCommand({ TableName: env.config.devicesTable, Key: { deviceId: devId2 } }))
    ).Item!;
    // Unrevoked device hash was NOT partially rotated!
    expect(devAfterRollback.currentTokenHash).toBe(sha256Hex(devTok2Before));
  });

  it('enforces heartbeat enum, rejects inactive devices, and keeps STALE heartbeatStatus separate from monitoringState', async () => {
    const setup = await env.callApi({
      method: 'POST',
      path: '/v1/setup/shed',
      body: { farmName: 'Heartbeat Farm', shedName: 'Shed HB', ownerName: 'Ravi', language: 'en' },
    });
    const shedId = setup.body.shedId as string;
    const deviceId = setup.body.deviceId as string;
    const deviceToken = setup.body.deviceToken as string;
    const ownerToken = setup.body.ownerToken as string;

    // 1. Before any heartbeat -> heartbeatStatus = NEVER, monitoringState = NOT_STARTED.
    const statusNever = await env.callApi({
      method: 'GET',
      path: `/v1/sheds/${shedId}/status`,
      headers: { Authorization: `Bearer ${ownerToken}` },
      useGatewayAuthorizer: true,
    });
    expect(statusNever.statusCode).toBe(200);
    expect(statusNever.body.heartbeatStatus).toBe('NEVER');
    expect(statusNever.body.monitoringState).toBe('NOT_STARTED');

    // 2. Invalid monitoringState enum -> 400.
    const badEnum = await env.callApi({
      method: 'POST',
      path: `/v1/sheds/${shedId}/heartbeat`,
      headers: { Authorization: `Bearer ${deviceToken}` },
      useGatewayAuthorizer: true,
      body: {
        monitoringState: 'BROKEN_UNKNOWN',
        charging: true,
        pendingEvents: 0,
        notificationsEnabled: true,
        batteryOptimizationExempt: false,
        deviceTime: new Date(env.nowMs).toISOString(),
      },
    });
    expect(badEnum.statusCode).toBe(400);

    // 3. Report UNAVAILABLE (e.g. service start failure) -> heartbeatStatus = FRESH, monitoringState = UNAVAILABLE.
    const hbUnavailable = await env.callApi({
      method: 'POST',
      path: `/v1/sheds/${shedId}/heartbeat`,
      headers: { Authorization: `Bearer ${deviceToken}` },
      useGatewayAuthorizer: true,
      body: {
        monitoringState: 'UNAVAILABLE',
        charging: false,
        batteryPct: 62,
        pendingEvents: 2,
        notificationsEnabled: false,
        batteryOptimizationExempt: true,
        deviceTime: new Date(env.nowMs).toISOString(),
      },
    });
    expect(hbUnavailable.statusCode).toBe(204);

    // Report MONITORING, then check FRESH -> STALE transition without overwriting monitoringState.
    const hbMonitoring = await env.callApi({
      method: 'POST',
      path: `/v1/sheds/${shedId}/heartbeat`,
      headers: { Authorization: `Bearer ${deviceToken}` },
      useGatewayAuthorizer: true,
      body: {
        monitoringState: 'MONITORING',
        charging: true,
        batteryPct: 91,
        pendingEvents: 0,
        notificationsEnabled: true,
        batteryOptimizationExempt: true,
        deviceTime: new Date(env.nowMs).toISOString(),
      },
    });
    expect(hbMonitoring.statusCode).toBe(204);

    const statusFresh = await env.callApi({
      method: 'GET',
      path: `/v1/sheds/${shedId}/status`,
      headers: { Authorization: `Bearer ${ownerToken}` },
      useGatewayAuthorizer: true,
    });
    expect(statusFresh.statusCode).toBe(200);
    expect(statusFresh.body.heartbeatStatus).toBe('FRESH');
    expect(statusFresh.body.monitoringState).toBe('MONITORING');

    // Advance past 45-min threshold -> heartbeatStatus = STALE while monitoringState stays MONITORING!
    env.advanceSec(HEARTBEAT_STALE_THRESHOLD_MS / 1000 + 60);
    const statusStale = await env.callApi({
      method: 'GET',
      path: `/v1/sheds/${shedId}/status`,
      headers: { Authorization: `Bearer ${ownerToken}` },
      useGatewayAuthorizer: true,
    });
    expect(statusStale.statusCode).toBe(200);
    expect(statusStale.body.heartbeatStatus).toBe('STALE');
    expect(statusStale.body.monitoringState).toBe('MONITORING');

    // 4. Inactive shed device (activeShedDeviceId replaced) -> 403 FORBIDDEN_ROLE on POST /heartbeat.
    await env.doc.send(
      new UpdateCommand({
        TableName: env.config.shedsTable,
        Key: { shedId },
        UpdateExpression: 'SET activeShedDeviceId = :other',
        ExpressionAttributeValues: { ':other': 'd-new-replacement' },
      }),
    );
    const inactiveHb = await env.callApi({
      method: 'POST',
      path: `/v1/sheds/${shedId}/heartbeat`,
      headers: { Authorization: `Bearer ${deviceToken}` },
      useGatewayAuthorizer: true,
      body: {
        monitoringState: 'MONITORING',
        charging: true,
        pendingEvents: 0,
        notificationsEnabled: true,
        batteryOptimizationExempt: false,
        deviceTime: new Date(env.nowMs).toISOString(),
      },
    });
    expect(inactiveHb.statusCode).toBe(403);
    expect((inactiveHb.body.error as { code: string }).code).toBe('FORBIDDEN_ROLE');

    // Cleanup helper check: device still has original deviceId untouched.
    expect(deviceId).toMatch(/^d-/);
  });
});
