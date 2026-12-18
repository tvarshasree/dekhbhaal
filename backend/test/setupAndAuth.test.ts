import { GetCommand, ScanCommand, UpdateCommand } from '@aws-sdk/lib-dynamodb';
import { afterAll, beforeAll, describe, expect, it } from 'vitest';
import { authenticateBearer } from '../src/handlers/authorizer';
import { sha256Hex } from '../src/lib/crypto';
import { createTestEnv, type TestEnv } from './helpers/ddbTestEnv';

describe('P0-4 Setup, Recovery, Auth, Token Refresh, and Pairing', () => {
  let env: TestEnv;

  beforeAll(async () => {
    env = await createTestEnv();
  });

  afterAll(async () => {
    await env.cleanup();
  });

  it('completes setup idempotently, stores no plaintext token, enforces secret & 24h recovery limits', async () => {
    const idempotencyKey = 'setup-key-alpha-001';
    const recoverySecret = 'my-strong-recovery-secret-123456';

    const first = await env.callApi({
      method: 'POST',
      path: '/v1/setup/shed',
      headers: { 'Idempotency-Key': idempotencyKey },
      body: {
        farmName: 'Sunrise Poultry',
        shedName: 'Shed A',
        ownerName: 'Ramesh',
        language: 'hi',
        recoverySecret,
      },
    });

    expect(first.statusCode).toBe(201);
    const shedId = first.body.shedId as string;
    const deviceId = first.body.deviceId as string;
    const firstToken = first.body.deviceToken as string;
    expect(shedId).toMatch(/^s-/);
    expect(typeof firstToken).toBe('string');
    expect(firstToken.length).toBeGreaterThanOrEqual(32);

    // Verify no plaintext token is stored in SetupIdempotency or Devices.
    const setupRow = await env.doc.send(
      new GetCommand({
        TableName: env.config.setupIdempotencyTable,
        Key: { setupKey: sha256Hex(idempotencyKey) },
      }),
    );
    expect(JSON.stringify(setupRow.Item)).not.toContain(firstToken);
    expect(JSON.stringify(setupRow.Item)).not.toContain(recoverySecret);

    const deviceRow = await env.doc.send(
      new GetCommand({ TableName: env.config.devicesTable, Key: { deviceId } }),
    );
    expect(deviceRow.Item?.currentTokenHash).toBe(sha256Hex(firstToken));
    expect(JSON.stringify(deviceRow.Item)).not.toContain(firstToken);

    // Missing or wrong recoverySecret returns 409 SETUP_ALREADY_COMPLETED (key alone never grants access).
    const noSecret = await env.callApi({
      method: 'POST',
      path: '/v1/setup/shed',
      headers: { 'Idempotency-Key': idempotencyKey },
      body: {
        farmName: 'Sunrise Poultry',
        shedName: 'Shed A',
        ownerName: 'Ramesh',
        language: 'hi',
      },
    });
    expect(noSecret.statusCode).toBe(409);
    expect((noSecret.body.error as { code: string }).code).toBe('SETUP_ALREADY_COMPLETED');

    const wrongSecret = await env.callApi({
      method: 'POST',
      path: '/v1/setup/shed',
      headers: { 'Idempotency-Key': idempotencyKey },
      body: {
        farmName: 'Sunrise Poultry',
        shedName: 'Shed A',
        ownerName: 'Ramesh',
        language: 'hi',
        recoverySecret: 'wrong-secret-attempt-value-000',
      },
    });
    expect(wrongSecret.statusCode).toBe(409);
    expect((wrongSecret.body.error as { code: string }).code).toBe('SETUP_ALREADY_COMPLETED');

    // Valid recovery rotates token up to 5 times within 24h.
    let latestToken = firstToken;
    for (let i = 0; i < 5; i++) {
      const recovered = await env.callApi({
        method: 'POST',
        path: '/v1/setup/shed',
        headers: { 'Idempotency-Key': idempotencyKey },
        body: {
          farmName: 'Sunrise Poultry',
          shedName: 'Shed A',
          ownerName: 'Ramesh',
          language: 'hi',
          recoverySecret,
        },
      });
      expect(recovered.statusCode).toBe(200);
      expect(recovered.body.shedId).toBe(shedId);
      expect(recovered.body.deviceId).toBe(deviceId);
      expect(recovered.body.deviceToken).not.toBe(latestToken);
      latestToken = recovered.body.deviceToken as string;
    }

    // 6th recovery succeeds count limit exceeded -> 429 RATE_LIMITED, no extra shed created.
    const sixth = await env.callApi({
      method: 'POST',
      path: '/v1/setup/shed',
      headers: { 'Idempotency-Key': idempotencyKey },
      body: {
        farmName: 'Sunrise Poultry',
        shedName: 'Shed A',
        ownerName: 'Ramesh',
        language: 'hi',
        recoverySecret,
      },
    });
    expect(sixth.statusCode).toBe(429);

    // After 24h recovery window expires -> 410 SETUP_RECOVERY_EXPIRED (and still no duplicate shed).
    env.advanceSec(24 * 60 * 60 + 5);
    const expiredRecovery = await env.callApi({
      method: 'POST',
      path: '/v1/setup/shed',
      headers: { 'Idempotency-Key': idempotencyKey },
      body: {
        farmName: 'Sunrise Poultry',
        shedName: 'Shed A',
        ownerName: 'Ramesh',
        language: 'hi',
        recoverySecret,
      },
    });
    expect(expiredRecovery.statusCode).toBe(410);
    expect((expiredRecovery.body.error as { code: string }).code).toBe('SETUP_RECOVERY_EXPIRED');

    // Lockout test with 5 wrong secret attempts on a fresh setup.
    const lockKey = 'setup-key-lockout-002';
    const lockSecret = 'correct-lockout-secret-9999';
    const lockSetup = await env.callApi({
      method: 'POST',
      path: '/v1/setup/shed',
      headers: { 'Idempotency-Key': lockKey },
      body: {
        farmName: 'Farm B',
        shedName: 'Shed B',
        ownerName: 'Mohan',
        language: 'en',
        recoverySecret: lockSecret,
      },
    });
    expect(lockSetup.statusCode).toBe(201);

    for (let i = 0; i < 5; i++) {
      const bad = await env.callApi({
        method: 'POST',
        path: '/v1/setup/shed',
        headers: { 'Idempotency-Key': lockKey },
        body: {
          farmName: 'Farm B',
          shedName: 'Shed B',
          ownerName: 'Mohan',
          language: 'en',
          recoverySecret: 'bad-guess-secret-12345678',
        },
      });
      expect(bad.statusCode).toBe(409);
    }

    // Now even the real secret is locked out!
    const afterLock = await env.callApi({
      method: 'POST',
      path: '/v1/setup/shed',
      headers: { 'Idempotency-Key': lockKey },
      body: {
        farmName: 'Farm B',
        shedName: 'Shed B',
        ownerName: 'Mohan',
        language: 'en',
        recoverySecret: lockSecret,
      },
    });
    expect(afterLock.statusCode).toBe(409);

    const sheds = await env.doc.send(new ScanCommand({ TableName: env.config.shedsTable }));
    expect(sheds.Items?.length).toBe(2);
  });

  it('handles simultaneous device refresh, idempotent previous-token retry, grace non-extension, and revocation', async () => {
    const setup = await env.callApi({
      method: 'POST',
      path: '/v1/setup/shed',
      headers: { 'Idempotency-Key': 'setup-refresh-test-001' },
      body: {
        farmName: 'Refresh Farm',
        shedName: 'Shed R',
        ownerName: 'Sita',
        language: 'en',
      },
    });
    const deviceId = setup.body.deviceId as string;
    const token0 = setup.body.deviceToken as string;

    // Two concurrent refresh calls with different refreshOpIds -> 1 wins, 1 loses with 409 CONFLICT.
    const [rA, rB] = await Promise.all([
      env.callApi({
        method: 'POST',
        path: '/v1/devices/refresh',
        headers: { Authorization: `Bearer ${token0}` },
        useGatewayAuthorizer: true,
        body: { refreshOpId: 'op-race-A' },
      }),
      env.callApi({
        method: 'POST',
        path: '/v1/devices/refresh',
        headers: { Authorization: `Bearer ${token0}` },
        useGatewayAuthorizer: true,
        body: { refreshOpId: 'op-race-B' },
      }),
    ]);

    const sorted = [rA, rB].sort((a, b) => a.statusCode - b.statusCode);
    expect(sorted[0].statusCode).toBe(200);
    expect(sorted[1].statusCode).toBe(409);

    const winnerOpId = rA.statusCode === 200 ? 'op-race-A' : 'op-race-B';
    const loserOpId = rA.statusCode === 200 ? 'op-race-B' : 'op-race-A';
    const winnerToken = sorted[0].body.deviceToken as string;

    const beforeRetry = (
      await env.doc.send(new GetCommand({ TableName: env.config.devicesTable, Key: { deviceId } }))
    ).Item as { previousTokenValidUntil: number };
    const originalGraceDeadline = beforeRetry.previousTokenValidUntil;

    // Previous token CANNOT start a DIFFERENT refreshOpId.
    const diffOpWithPrev = await env.callApi({
      method: 'POST',
      path: '/v1/devices/refresh',
      headers: { Authorization: `Bearer ${token0}` },
      useGatewayAuthorizer: true,
      body: { refreshOpId: loserOpId },
    });
    expect(diffOpWithPrev.statusCode).toBe(409);

    // Advance 60 seconds and retry the SAME refreshOpId with previous token (lost response recovery).
    env.advanceSec(60);
    const lostRetry = await env.callApi({
      method: 'POST',
      path: '/v1/devices/refresh',
      headers: { Authorization: `Bearer ${token0}` },
      useGatewayAuthorizer: true,
      body: { refreshOpId: winnerOpId },
    });
    expect(lostRetry.statusCode).toBe(200);
    const tokenAfterRetry = lostRetry.body.deviceToken as string;
    expect(tokenAfterRetry).not.toBe(winnerToken);

    // Grace deadline was NOT extended by the retry.
    const afterRetry = (
      await env.doc.send(new GetCommand({ TableName: env.config.devicesTable, Key: { deviceId } }))
    ).Item as { previousTokenValidUntil: number };
    expect(afterRetry.previousTokenValidUntil).toBe(originalGraceDeadline);

    // Advance past original 5-minute grace window -> previous token is now rejected with TOKEN_ROTATED.
    env.advanceSec(250);
    await expect(
      authenticateBearer(`Bearer ${token0}`, {
        doc: env.doc,
        config: env.config,
        logger: env.logger,
        nowMs: () => env.nowMs,
      }),
    ).rejects.toMatchObject({ statusCode: 401, code: 'TOKEN_ROTATED' });

    const authExpiredPrev = await env.callAuthorizer(`Bearer ${token0}`);
    expect(authExpiredPrev.context).toEqual({ authError: 'TOKEN_ROTATED' });

    // Current token works until revoked.
    const authCurrentOk = await env.callAuthorizer(`Bearer ${tokenAfterRetry}`);
    expect(authCurrentOk.isAuthorized).toBe(true);

    // Revoking device overrides BOTH current and previous tokens immediately in DB.
    await env.doc.send(
      new UpdateCommand({
        TableName: env.config.devicesTable,
        Key: { deviceId },
        UpdateExpression: 'SET revokedAt = :now, previousTokenValidUntil = :future',
        ExpressionAttributeValues: {
          ':now': new Date(env.nowMs).toISOString(),
          ':future': Math.floor(env.nowMs / 1000) + 600,
        },
      }),
    );

    const authRevokedCurrent = await env.callAuthorizer(`Bearer ${tokenAfterRetry}`);
    const authRevokedPrev = await env.callAuthorizer(`Bearer ${token0}`);
    expect(authRevokedCurrent.context).toEqual({ authError: 'TOKEN_REVOKED' });
    expect(authRevokedPrev.context).toEqual({ authError: 'TOKEN_REVOKED' });
  });

  it('enforces SHED_OWNER vs SHED_DEVICE vs CARETAKER roles, cross-shed isolation, max 3 concurrent pairing codes, expiry before TTL, and join rate limits', async () => {
    const setupA = await env.callApi({
      method: 'POST',
      path: '/v1/setup/shed',
      body: { farmName: 'Farm A', shedName: 'Shed 1', ownerName: 'Owner A', language: 'en' },
    });
    const shedA = setupA.body.shedId as string;
    const ownerDeviceA = setupA.body.deviceId as string;
    const tokenA = setupA.body.deviceToken as string;
    const ownerTokenA = setupA.body.ownerToken as string;

    const setupB = await env.callApi({
      method: 'POST',
      path: '/v1/setup/shed',
      body: { farmName: 'Farm B', shedName: 'Shed 2', ownerName: 'Owner B', language: 'en' },
    });
    const shedB = setupB.body.shedId as string;
    const tokenB = setupB.body.deviceToken as string;

    // SHED_DEVICE token cannot create pairing codes -> 403 FORBIDDEN_ROLE.
    const devicePairingForbidden = await env.callApi({
      method: 'POST',
      path: `/v1/sheds/${shedA}/pairing-code`,
      headers: { Authorization: `Bearer ${tokenA}` },
      useGatewayAuthorizer: true,
      body: { rank: 'PRIMARY' },
    });
    expect(devicePairingForbidden.statusCode).toBe(403);
    expect((devicePairingForbidden.body.error as { code: string }).code).toBe('FORBIDDEN_ROLE');

    // Cross-shed pairing code creation -> 403 NOT_A_MEMBER.
    const crossPairing = await env.callApi({
      method: 'POST',
      path: `/v1/sheds/${shedB}/pairing-code`,
      headers: { Authorization: `Bearer ${ownerTokenA}` },
      useGatewayAuthorizer: true,
      body: { rank: 'PRIMARY' },
    });
    expect(crossPairing.statusCode).toBe(403);
    expect((crossPairing.body.error as { code: string }).code).toBe('NOT_A_MEMBER');

    // Concurrently create 4 pairing codes for shedA -> 3 succeed, 1 hits MAX_ACTIVE_CODES (409).
    const codeResponses = await Promise.all(
      [1, 2, 3, 4].map((idx) =>
        env.callApi({
          method: 'POST',
          path: `/v1/sheds/${shedA}/pairing-code`,
          headers: { Authorization: `Bearer ${ownerTokenA}` },
          useGatewayAuthorizer: true,
          body: idx === 1 ? { rank: 'PRIMARY' } : { rank: 'BACKUP', backupOrder: idx },
        }),
      ),
    );
    const createdCodes = codeResponses.filter((r) => r.statusCode === 201);
    const rejectedCodes = codeResponses.filter((r) => r.statusCode === 409);
    expect(createdCodes.length).toBe(3);
    expect(rejectedCodes.length).toBe(1);

    const code1 = createdCodes[0].body.code as string;
    const code2 = createdCodes[1].body.code as string;
    const code3 = createdCodes[2].body.code as string;

    // Caretaker joins using code1.
    const join1 = await env.callApi({
      method: 'POST',
      path: '/v1/caretakers/join',
      sourceIp: '10.0.0.5',
      body: { pairingCode: code1, name: 'Caretaker Raju', language: 'hi' },
    });
    expect(join1.statusCode).toBe(201);
    const caretakerToken = join1.body.deviceToken as string;

    // Redeeming same code again -> 409 PAIRING_CODE_USED.
    const reuse = await env.callApi({
      method: 'POST',
      path: '/v1/caretakers/join',
      sourceIp: '10.0.0.6',
      body: { pairingCode: code1, name: 'Duplicate Join', language: 'en' },
    });
    expect(reuse.statusCode).toBe(409);
    expect((reuse.body.error as { code: string }).code).toBe('PAIRING_CODE_USED');

    // Caretaker cannot create pairing codes (403 FORBIDDEN_ROLE) or upload shed events (403 FORBIDDEN_ROLE).
    const caretakerCreateCode = await env.callApi({
      method: 'POST',
      path: `/v1/sheds/${shedA}/pairing-code`,
      headers: { Authorization: `Bearer ${caretakerToken}` },
      useGatewayAuthorizer: true,
      body: { rank: 'BACKUP', backupOrder: 1 },
    });
    expect(caretakerCreateCode.statusCode).toBe(403);
    expect((caretakerCreateCode.body.error as { code: string }).code).toBe('FORBIDDEN_ROLE');

    const caretakerUploadEvents = await env.callApi({
      method: 'POST',
      path: `/v1/sheds/${shedA}/events/batch`,
      headers: { Authorization: `Bearer ${caretakerToken}` },
      useGatewayAuthorizer: true,
      body: {
        events: [
          {
            eventId: 'evt-forbid-1',
            incidentId: 'inc-forbid-1',
            type: 'POSSIBLE_POWER_INTERRUPTION',
            occurredAt: new Date(env.nowMs - 1000).toISOString(),
          },
        ],
      },
    });
    expect(caretakerUploadEvents.statusCode).toBe(403);
    expect((caretakerUploadEvents.body.error as { code: string }).code).toBe('FORBIDDEN_ROLE');

    // Cross-shed device cannot upload events to shedA (403 NOT_A_MEMBER).
    const crossEvents = await env.callApi({
      method: 'POST',
      path: `/v1/sheds/${shedA}/events/batch`,
      headers: { Authorization: `Bearer ${tokenB}` },
      useGatewayAuthorizer: true,
      body: {
        events: [
          {
            eventId: 'evt-cross-1',
            incidentId: 'inc-cross-1',
            type: 'POSSIBLE_POWER_INTERRUPTION',
            occurredAt: new Date(env.nowMs - 1000).toISOString(),
          },
        ],
      },
    });
    expect(crossEvents.statusCode).toBe(403);

    // If Shed.activeShedDeviceId no longer points to ownerDeviceA, ownerDeviceA is rejected as stale device.
    await env.doc.send(
      new UpdateCommand({
        TableName: env.config.shedsTable,
        Key: { shedId: shedA },
        UpdateExpression: 'SET activeShedDeviceId = :other',
        ExpressionAttributeValues: { ':other': 'd_replaced_device' },
      }),
    );
    const staleUpload = await env.callApi({
      method: 'POST',
      path: `/v1/sheds/${shedA}/events/batch`,
      headers: { Authorization: `Bearer ${tokenA}` },
      useGatewayAuthorizer: true,
      body: {
        events: [
          {
            eventId: 'evt-stale-1',
            incidentId: 'inc-stale-1',
            type: 'POSSIBLE_POWER_INTERRUPTION',
            occurredAt: new Date(env.nowMs - 1000).toISOString(),
          },
        ],
      },
    });
    expect(staleUpload.statusCode).toBe(403);
    // Restore activeShedDeviceId for cleanliness.
    await env.doc.send(
      new UpdateCommand({
        TableName: env.config.shedsTable,
        Key: { shedId: shedA },
        UpdateExpression: 'SET activeShedDeviceId = :orig',
        ExpressionAttributeValues: { ':orig': ownerDeviceA },
      }),
    );

    // Advance past 15-minute pairing code TTL without DynamoDB deleting item -> 410 PAIRING_CODE_EXPIRED, AND owner can create new codes because expired codes are pruned!
    env.advanceSec(16 * 60);
    const expiredJoin = await env.callApi({
      method: 'POST',
      path: '/v1/caretakers/join',
      sourceIp: '10.0.0.7',
      body: { pairingCode: code2, name: 'Late Caretaker', language: 'en' },
    });
    expect(expiredJoin.statusCode).toBe(410);
    expect((expiredJoin.body.error as { code: string }).code).toBe('PAIRING_CODE_EXPIRED');

    // Because expired code2 & code3 pruned on read/create, creating a new code succeeds.
    const freshCodeAfterExpiry = await env.callApi({
      method: 'POST',
      path: `/v1/sheds/${shedA}/pairing-code`,
      headers: { Authorization: `Bearer ${ownerTokenA}` },
      useGatewayAuthorizer: true,
      body: { rank: 'BACKUP', backupOrder: 4 },
    });
    expect(freshCodeAfterExpiry.statusCode).toBe(201);
    expect(freshCodeAfterExpiry.body.code).not.toBe(code3);

    // Brute-force join rate limiter triggers 429 RATE_LIMITED after MAX_IP_FAILED_JOINS (5) attempts per IP.
    for (let i = 0; i < 5; i++) {
      const attempt = await env.callApi({
        method: 'POST',
        path: '/v1/caretakers/join',
        sourceIp: '203.0.113.99',
        body: { pairingCode: `00000${i}`, name: 'Probe', language: 'en' },
      });
      expect(attempt.statusCode).toBe(404);
    }
    const throttled = await env.callApi({
      method: 'POST',
      path: '/v1/caretakers/join',
      sourceIp: '203.0.113.99',
      body: { pairingCode: '999999', name: 'Probe', language: 'en' },
    });
    expect(throttled.statusCode).toBe(429);
  });
});
