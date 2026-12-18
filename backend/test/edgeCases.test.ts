import { GetCommand, QueryCommand, UpdateCommand } from '@aws-sdk/lib-dynamodb';
import type { DynamoDBStreamEvent } from 'aws-lambda';
import { afterAll, beforeAll, describe, expect, it } from 'vitest';
import { authenticateBearer } from '../src/handlers/authorizer';
import { handleNotifierStream } from '../src/handlers/notifier';
import { signSyncCursor } from '../src/lib/cursor';
import { JOIN_WINDOW_SECONDS } from '../src/lib/rateLimit';
import { TOKEN_LIFETIME_MS } from '../src/routes/setup';
import { createTestEnv, type TestEnv } from './helpers/ddbTestEnv';

describe('P0-4 Edge Cases: Validation, Concurrency, Chronological Sort, Sync Pagination, and Stream Faults', () => {
  let env: TestEnv;

  beforeAll(async () => {
    env = await createTestEnv();
  });

  afterAll(async () => {
    await env.cleanup();
  });

  it('rejects oversized bodies, malformed JSON, invalid setup inputs, empty/oversized event batches, and bad pairing ranks', async () => {
    const oversized = { farmName: 'x'.repeat(70 * 1024) };
    const tooLarge = await env.callApi({
      method: 'POST',
      path: '/v1/setup/shed',
      body: oversized,
    });
    expect(tooLarge.statusCode).toBe(413);

    const badJson = await env.callApi({
      method: 'POST',
      path: '/v1/setup/shed',
      body: '{bad-json',
    });
    expect(badJson.statusCode).toBe(400);

    const shortSecret = await env.callApi({
      method: 'POST',
      path: '/v1/setup/shed',
      body: {
        farmName: 'F1',
        shedName: 'S1',
        ownerName: 'O1',
        language: 'en',
        recoverySecret: 'too-short',
      },
    });
    expect(shortSecret.statusCode).toBe(400);

    const setup = await env.callApi({
      method: 'POST',
      path: '/v1/setup/shed',
      body: { farmName: 'Edge Farm', shedName: 'Edge Shed', ownerName: 'Owner', language: 'en' },
    });
    expect(setup.statusCode).toBe(201);
    const shedId = setup.body.shedId as string;
    const token = setup.body.deviceToken as string;
    const ownerToken = setup.body.ownerToken as string;

    const badRank = await env.callApi({
      method: 'POST',
      path: `/v1/sheds/${shedId}/pairing-code`,
      headers: { Authorization: `Bearer ${ownerToken}` },
      useGatewayAuthorizer: true,
      body: { rank: 'ADMIN' },
    });
    expect(badRank.statusCode).toBe(400);

    const badBackupOrder = await env.callApi({
      method: 'POST',
      path: `/v1/sheds/${shedId}/pairing-code`,
      headers: { Authorization: `Bearer ${ownerToken}` },
      useGatewayAuthorizer: true,
      body: { rank: 'BACKUP', backupOrder: 0 },
    });
    expect(badBackupOrder.statusCode).toBe(400);

    const emptyBatch = await env.callApi({
      method: 'POST',
      path: `/v1/sheds/${shedId}/events/batch`,
      headers: { Authorization: `Bearer ${token}` },
      useGatewayAuthorizer: true,
      body: { events: [] },
    });
    expect(emptyBatch.statusCode).toBe(400);

    const tooManyEvents = await env.callApi({
      method: 'POST',
      path: `/v1/sheds/${shedId}/events/batch`,
      headers: { Authorization: `Bearer ${token}` },
      useGatewayAuthorizer: true,
      body: {
        events: Array.from({ length: 51 }, (_, i) => ({
          eventId: `e-${i}`,
          type: 'MONITORING_STARTED',
          occurredAt: new Date(env.nowMs - 1000).toISOString(),
        })),
      },
    });
    expect(tooManyEvents.statusCode).toBe(400);
  });

  it('handles concurrent setup recovery CAS race, revoked-device setup recovery block, and auth/refresh edge cases', async () => {
    const idempKey = 'edge-concurrent-recovery-key';
    const recoverySecret = 'super-strong-recovery-secret-edge';

    const init = await env.callApi({
      method: 'POST',
      path: '/v1/setup/shed',
      headers: { 'Idempotency-Key': idempKey },
      body: {
        farmName: 'Race Farm',
        shedName: 'Race Shed',
        ownerName: 'Race Owner',
        language: 'en',
        recoverySecret,
      },
    });
    expect(init.statusCode).toBe(201);
    const deviceId = init.body.deviceId as string;

    // Two concurrent valid recovery attempts: version CAS lets one succeed (200) and rejects contender (409).
    const [recA, recB] = await Promise.all([
      env.callApi({
        method: 'POST',
        path: '/v1/setup/shed',
        headers: { 'Idempotency-Key': idempKey },
        body: {
          farmName: 'Race Farm',
          shedName: 'Race Shed',
          ownerName: 'Race Owner',
          language: 'en',
          recoverySecret,
        },
      }),
      env.callApi({
        method: 'POST',
        path: '/v1/setup/shed',
        headers: { 'Idempotency-Key': idempKey },
        body: {
          farmName: 'Race Farm',
          shedName: 'Race Shed',
          ownerName: 'Race Owner',
          language: 'en',
          recoverySecret,
        },
      }),
    ]);
    const codes = [recA.statusCode, recB.statusCode].sort((a, b) => a - b);
    expect(codes).toEqual([200, 409]);

    const currentToken = (recA.statusCode === 200 ? recA : recB).body.deviceToken as string;

    // Auth header validation edge cases.
    await expect(
      authenticateBearer(undefined, { doc: env.doc, config: env.config, nowMs: () => env.nowMs }),
    ).rejects.toMatchObject({ statusCode: 401, code: 'UNAUTHENTICATED' });
    await expect(
      authenticateBearer('Basic abc', { doc: env.doc, config: env.config, nowMs: () => env.nowMs }),
    ).rejects.toMatchObject({ statusCode: 401, code: 'UNAUTHENTICATED' });
    await expect(
      authenticateBearer('Bearer   ', { doc: env.doc, config: env.config, nowMs: () => env.nowMs }),
    ).rejects.toMatchObject({ statusCode: 401, code: 'UNAUTHENTICATED' });

    // Missing refreshOpId -> 400.
    const missingOp = await env.callApi({
      method: 'POST',
      path: '/v1/devices/refresh',
      headers: { Authorization: `Bearer ${currentToken}` },
      useGatewayAuthorizer: true,
      body: {},
    });
    expect(missingOp.statusCode).toBe(400);

    // Perform a refresh, then try reusing the same refreshOpId with the NEW current token -> 409.
    const okRefresh = await env.callApi({
      method: 'POST',
      path: '/v1/devices/refresh',
      headers: { Authorization: `Bearer ${currentToken}` },
      useGatewayAuthorizer: true,
      body: { refreshOpId: 'op-repeat-on-current' },
    });
    expect(okRefresh.statusCode).toBe(200);
    const refreshedToken = okRefresh.body.deviceToken as string;

    const repeatWithCurrent = await env.callApi({
      method: 'POST',
      path: '/v1/devices/refresh',
      headers: { Authorization: `Bearer ${refreshedToken}` },
      useGatewayAuthorizer: true,
      body: { refreshOpId: 'op-repeat-on-current' },
    });
    expect(repeatWithCurrent.statusCode).toBe(409);

    // Revoked device blocks setup recovery too.
    await env.doc.send(
      new UpdateCommand({
        TableName: env.config.devicesTable,
        Key: { deviceId },
        UpdateExpression: 'SET revokedAt = :r',
        ExpressionAttributeValues: { ':r': new Date(env.nowMs).toISOString() },
      }),
    );
    const recoverRevoked = await env.callApi({
      method: 'POST',
      path: '/v1/setup/shed',
      headers: { 'Idempotency-Key': idempKey },
      body: {
        farmName: 'Race Farm',
        shedName: 'Race Shed',
        ownerName: 'Race Owner',
        language: 'en',
        recoverySecret,
      },
    });
    expect(recoverRevoked.statusCode).toBe(409);

    // Expired token (>30d) on separate shed returns 401 TOKEN_EXPIRED.
    const setupExp = await env.callApi({
      method: 'POST',
      path: '/v1/setup/shed',
      body: { farmName: 'Exp Farm', shedName: 'Exp Shed', ownerName: 'Exp', language: 'en' },
    });
    const expToken = setupExp.body.deviceToken as string;
    const savedNow = env.nowMs;
    env.setNowMs(savedNow + TOKEN_LIFETIME_MS + 1000);
    await expect(
      authenticateBearer(`Bearer ${expToken}`, { doc: env.doc, config: env.config, nowMs: () => env.nowMs }),
    ).rejects.toMatchObject({ statusCode: 401, code: 'TOKEN_EXPIRED' });
    const gwExpired = await env.callAuthorizer(`Bearer ${expToken}`);
    expect(gwExpired.context).toEqual({ authError: 'TOKEN_EXPIRED' });
    const gwExpiredApi = await env.callApi({
      method: 'POST',
      path: '/v1/devices/refresh',
      headers: { Authorization: `Bearer ${expToken}` },
      useGatewayAuthorizer: true,
      body: { refreshOpId: 'expired-refresh-op' },
    });
    expect(gwExpiredApi.statusCode).toBe(401);
    expect(gwExpiredApi.body).toMatchObject({ error: { code: 'TOKEN_EXPIRED' } });
    env.setNowMs(savedNow);
  });

  it('handles concurrent pairing redemption race, rate-limit window recovery, and freezes ordered caretaker alertPlan', async () => {
    const setup = await env.callApi({
      method: 'POST',
      path: '/v1/setup/shed',
      body: { farmName: 'Ladder Farm', shedName: 'Ladder Shed', ownerName: 'Boss', language: 'en' },
    });
    const shedId = setup.body.shedId as string;
    const deviceToken = setup.body.deviceToken as string;
    const ownerToken = setup.body.ownerToken as string;

    // Create PRIMARY, BACKUP order 2, BACKUP order 1 pairing codes.
    const pCodeRes = await env.callApi({
      method: 'POST',
      path: `/v1/sheds/${shedId}/pairing-code`,
      headers: { Authorization: `Bearer ${ownerToken}` },
      useGatewayAuthorizer: true,
      body: { rank: 'PRIMARY' },
    });
    const b2CodeRes = await env.callApi({
      method: 'POST',
      path: `/v1/sheds/${shedId}/pairing-code`,
      headers: { Authorization: `Bearer ${ownerToken}` },
      useGatewayAuthorizer: true,
      body: { rank: 'BACKUP', backupOrder: 2 },
    });
    const b1CodeRes = await env.callApi({
      method: 'POST',
      path: `/v1/sheds/${shedId}/pairing-code`,
      headers: { Authorization: `Bearer ${ownerToken}` },
      useGatewayAuthorizer: true,
      body: { rank: 'BACKUP', backupOrder: 1 },
    });

    // Race two callers to redeem the PRIMARY pairing code simultaneously -> 1 gets 201, 1 gets 409 PAIRING_CODE_USED.
    const [joinWinOrLoseA, joinWinOrLoseB] = await Promise.all([
      env.callApi({
        method: 'POST',
        path: '/v1/caretakers/join',
        sourceIp: '198.51.100.1',
        body: { pairingCode: pCodeRes.body.code, name: 'Primary A', language: 'en' },
      }),
      env.callApi({
        method: 'POST',
        path: '/v1/caretakers/join',
        sourceIp: '198.51.100.2',
        body: { pairingCode: pCodeRes.body.code, name: 'Primary B', language: 'en' },
      }),
    ]);
    const joinStatuses = [joinWinOrLoseA.statusCode, joinWinOrLoseB.statusCode].sort((a, b) => a - b);
    expect(joinStatuses).toEqual([201, 409]);
    const loser = joinWinOrLoseA.statusCode === 409 ? joinWinOrLoseA : joinWinOrLoseB;
    expect((loser.body.error as { code: string }).code).toBe('PAIRING_CODE_USED');
    const primaryId = (joinWinOrLoseA.statusCode === 201 ? joinWinOrLoseA : joinWinOrLoseB).body.caretakerId as string;

    const joinB2 = await env.callApi({
      method: 'POST',
      path: '/v1/caretakers/join',
      body: { pairingCode: b2CodeRes.body.code, name: 'Backup 2', language: 'en' },
    });
    const backup2Id = joinB2.body.caretakerId as string;

    const joinB1 = await env.callApi({
      method: 'POST',
      path: '/v1/caretakers/join',
      body: { pairingCode: b1CodeRes.body.code, name: 'Backup 1', language: 'en' },
    });
    const backup1Id = joinB1.body.caretakerId as string;

    // Trigger interruption incident and verify frozen alertPlan step ordering: PRIMARY -> BACKUP(1) -> BACKUP(2) -> REPEATs.
    const incId = 'inc_ladder_order_1';
    const evtRes = await env.callApi({
      method: 'POST',
      path: `/v1/sheds/${shedId}/events/batch`,
      headers: { Authorization: `Bearer ${deviceToken}` },
      useGatewayAuthorizer: true,
      body: {
        events: [
          {
            eventId: 'evt-ladder-1',
            incidentId: incId,
            type: 'POSSIBLE_POWER_INTERRUPTION',
            occurredAt: new Date(env.nowMs - 2000).toISOString(),
          },
        ],
      },
    });
    expect(evtRes.statusCode).toBe(200);

    const incRow = (
      await env.doc.send(new GetCommand({ TableName: env.config.incidentsTable, Key: { incidentId: incId } }))
    ).Item as { alertPlan: { steps: Array<{ attemptType: string; caretakerIds: string[]; offsetMin: number }> } };

    expect(incRow.alertPlan.steps[0]).toMatchObject({ attemptType: 'INITIAL', caretakerIds: [primaryId], offsetMin: 0 });
    expect(incRow.alertPlan.steps[1]).toMatchObject({ attemptType: 'ESCALATION', caretakerIds: [backup1Id], offsetMin: 5 });
    expect(incRow.alertPlan.steps[2]).toMatchObject({ attemptType: 'ESCALATION', caretakerIds: [backup2Id], offsetMin: 10 });
    expect(incRow.alertPlan.steps[3].attemptType).toBe('REPEAT');
    expect(incRow.alertPlan.steps.length).toBe(6);

    // Rate-limit IP cooldown recovery: exhaust 5 failures -> blocked (429), then advance past JOIN_WINDOW_SECONDS -> allowed (404).
    const testIp = '198.51.100.77';
    for (let i = 0; i < 5; i++) {
      const r = await env.callApi({
        method: 'POST',
        path: '/v1/caretakers/join',
        sourceIp: testIp,
        body: { pairingCode: `99999${i}`, name: 'Bad', language: 'en' },
      });
      expect(r.statusCode).toBe(404);
    }
    const blocked = await env.callApi({
      method: 'POST',
      path: '/v1/caretakers/join',
      sourceIp: testIp,
      body: { pairingCode: '999999', name: 'Bad', language: 'en' },
    });
    expect(blocked.statusCode).toBe(429);

    env.advanceSec(JOIN_WINDOW_SECONDS + 1);
    const recoveredAttempt = await env.callApi({
      method: 'POST',
      path: '/v1/caretakers/join',
      sourceIp: testIp,
      body: { pairingCode: '888888', name: 'Reset', language: 'en' },
    });
    expect(recoveredAttempt.statusCode).toBe(404);
  });

  it('handles MONITORING_STARTED/STOPPED, reverse-array chronological sort, conflicting eventId rejection, ACKNOWLEDGED placeholder preservation, and sync pagination', async () => {
    const setupA = await env.callApi({
      method: 'POST',
      path: '/v1/setup/shed',
      body: { farmName: 'Sync Edge A', shedName: 'Shed A', ownerName: 'Owner A', language: 'en' },
    });
    const shedA = setupA.body.shedId as string;
    const tokenA = setupA.body.deviceToken as string;

    const setupB = await env.callApi({
      method: 'POST',
      path: '/v1/setup/shed',
      body: { farmName: 'Sync Edge B', shedName: 'Shed B', ownerName: 'Owner B', language: 'en' },
    });
    const shedB = setupB.body.shedId as string;
    const tokenB = setupB.body.deviceToken as string;

    // 1. MONITORING_STARTED -> MONITORING_STOPPED update monitoringState without creating ShedChanges rows.
    const monBatch = await env.callApi({
      method: 'POST',
      path: `/v1/sheds/${shedA}/events/batch`,
      headers: { Authorization: `Bearer ${tokenA}` },
      useGatewayAuthorizer: true,
      body: {
        events: [
          { eventId: 'm-start-1', type: 'MONITORING_STARTED', occurredAt: new Date(env.nowMs - 50_000).toISOString() },
          { eventId: 'm-stop-1', type: 'MONITORING_STOPPED', occurredAt: new Date(env.nowMs - 40_000).toISOString() },
        ],
      },
    });
    expect(monBatch.statusCode).toBe(200);
    const shedAfterMon = (await env.doc.send(new GetCommand({ TableName: env.config.shedsTable, Key: { shedId: shedA } }))).Item!;
    expect(shedAfterMon.monitoringState).toBe('STOPPED');
    expect(shedAfterMon.syncSeq).toBe(2);

    const changesAfterMon = await env.doc.send(
      new QueryCommand({
        TableName: env.config.shedChangesTable,
        KeyConditionExpression: 'shedId = :s',
        ExpressionAttributeValues: { ':s': shedA },
      }),
    );
    expect((changesAfterMon.Items ?? []).length).toBe(0);

    // 2. Single batch submitting CHARGING_RESUMED (t2) at index 0 BEFORE POSSIBLE_POWER_INTERRUPTION (t1 < t2) at index 1:
    // chronological sort processes t1 first (ALERT_PENDING), then t2 updates chargingResumedAt, keeping original indices!
    const t1 = new Date(env.nowMs - 30_000).toISOString();
    const t2 = new Date(env.nowMs - 10_000).toISOString();
    const revInc = 'inc_reverse_array_1';
    const revBatch = await env.callApi({
      method: 'POST',
      path: `/v1/sheds/${shedA}/events/batch`,
      headers: { Authorization: `Bearer ${tokenA}` },
      useGatewayAuthorizer: true,
      body: {
        events: [
          { eventId: 'evt-rev-resumed', incidentId: revInc, type: 'CHARGING_RESUMED', occurredAt: t2 },
          { eventId: 'evt-rev-interrupt', incidentId: revInc, type: 'POSSIBLE_POWER_INTERRUPTION', occurredAt: t1 },
        ],
      },
    });
    expect(revBatch.statusCode).toBe(200);
    const revResults = revBatch.body.results as Array<{ eventId: string; status: string; incident: { state: string } }>;
    expect(revResults[0].eventId).toBe('evt-rev-resumed');
    expect(revResults[1].eventId).toBe('evt-rev-interrupt');
    expect(revResults[1].incident.state).toBe('ALERT_PENDING');

    const revIncRow = (
      await env.doc.send(new GetCommand({ TableName: env.config.incidentsTable, Key: { incidentId: revInc } }))
    ).Item!;
    expect(revIncRow.state).toBe('ALERT_PENDING');
    expect(revIncRow.placeholder).toBe(false);
    expect(revIncRow.openedAt).toBe(t1);
    expect(revIncRow.chargingResumedAt).toBe(t2);

    // 3. Conflicting POSSIBLE_POWER_INTERRUPTION with a different eventId on already-opened non-placeholder incident -> per-event rejected.
    const conflictBatch = await env.callApi({
      method: 'POST',
      path: `/v1/sheds/${shedA}/events/batch`,
      headers: { Authorization: `Bearer ${tokenA}` },
      useGatewayAuthorizer: true,
      body: {
        events: [
          {
            eventId: 'evt-conflict-different-id',
            incidentId: revInc,
            type: 'POSSIBLE_POWER_INTERRUPTION',
            occurredAt: new Date(env.nowMs - 5_000).toISOString(),
          },
        ],
      },
    });
    expect(conflictBatch.statusCode).toBe(200);
    expect((conflictBatch.body.results as Array<{ status: string }>)[0].status).toBe('rejected');

    // 4. Placeholder already ACKNOWLEDGED preserves state='ACKNOWLEDGED' and keeps alertPending unset on late interruption.
    const ackPlaceholderInc = 'inc_ack_placeholder_1';
    await env.callApi({
      method: 'POST',
      path: `/v1/sheds/${shedA}/events/batch`,
      headers: { Authorization: `Bearer ${tokenA}` },
      useGatewayAuthorizer: true,
      body: {
        events: [
          {
            eventId: 'evt-ack-ph-resumed',
            incidentId: ackPlaceholderInc,
            type: 'CHARGING_RESUMED',
            occurredAt: new Date(env.nowMs - 8_000).toISOString(),
          },
        ],
      },
    });
    await env.doc.send(
      new UpdateCommand({
        TableName: env.config.incidentsTable,
        Key: { incidentId: ackPlaceholderInc },
        UpdateExpression: 'SET #st = :ack, ackAt = :at',
        ExpressionAttributeNames: { '#st': 'state' },
        ExpressionAttributeValues: { ':ack': 'ACKNOWLEDGED', ':at': new Date(env.nowMs - 6_000).toISOString() },
      }),
    );

    const lateForAck = await env.callApi({
      method: 'POST',
      path: `/v1/sheds/${shedA}/events/batch`,
      headers: { Authorization: `Bearer ${tokenA}` },
      useGatewayAuthorizer: true,
      body: {
        events: [
          {
            eventId: 'evt-ack-ph-int',
            incidentId: ackPlaceholderInc,
            type: 'POSSIBLE_POWER_INTERRUPTION',
            occurredAt: new Date(env.nowMs - 25_000).toISOString(),
          },
        ],
      },
    });
    expect((lateForAck.body.results as Array<{ incident: { state: string } }>)[0].incident.state).toBe('ACKNOWLEDGED');
    const ackRow = (
      await env.doc.send(new GetCommand({ TableName: env.config.incidentsTable, Key: { incidentId: ackPlaceholderInc } }))
    ).Item!;
    expect(ackRow.state).toBe('ACKNOWLEDGED');
    expect(ackRow.placeholder).toBe(false);
    expect(ackRow.alertPending).toBeUndefined();

    // 5. Cross-shed & missing incident GET checks.
    const crossInc = await env.callApi({
      method: 'GET',
      path: `/v1/incidents/${revInc}`,
      headers: { Authorization: `Bearer ${tokenB}` },
      useGatewayAuthorizer: true,
    });
    expect(crossInc.statusCode).toBe(403);

    const crossWrite = await env.callApi({
      method: 'POST',
      path: `/v1/sheds/${shedB}/events/batch`,
      headers: { Authorization: `Bearer ${tokenB}` },
      useGatewayAuthorizer: true,
      body: {
        events: [{ eventId: 'evt-cross-write', incidentId: revInc, type: 'CHARGING_RESUMED', occurredAt: t2 }],
      },
    });
    expect(crossWrite.body.results).toMatchObject([{ status: 'rejected', error: { code: 'NOT_A_MEMBER' } }]);

    const missingInc = await env.callApi({
      method: 'GET',
      path: '/v1/incidents/inc_does_not_exist',
      headers: { Authorization: `Bearer ${tokenA}` },
      useGatewayAuthorizer: true,
    });
    expect(missingInc.statusCode).toBe(404);

    // 6. Sync cursor edge cases: caught-up cursor, ahead cursor, wrong-shed cursor, tampered cursor, paginated sync (limit=2).
    const syncCursorStart = signSyncCursor(shedA, 2, env.config.cursorHmacSecret);
    const syncPage1 = await env.callApi({
      method: 'GET',
      path: `/v1/sheds/${shedA}/sync`,
      queryStringParameters: { cursor: syncCursorStart, limit: '2' },
      headers: { Authorization: `Bearer ${tokenA}` },
      useGatewayAuthorizer: true,
    });
    expect(syncPage1.statusCode).toBe(200);
    expect((syncPage1.body.changes as unknown[]).length).toBe(2);
    expect(syncPage1.body.hasMore).toBe(true);

    const syncPage2 = await env.callApi({
      method: 'GET',
      path: `/v1/sheds/${shedA}/sync`,
      queryStringParameters: { cursor: syncPage1.body.nextCursor as string, limit: '2' },
      headers: { Authorization: `Bearer ${tokenA}` },
      useGatewayAuthorizer: true,
    });
    expect(syncPage2.statusCode).toBe(200);
    expect(syncPage2.body.hasMore).toBe(false);

    // Caught up cursor returns empty changes.
    const caughtUp = await env.callApi({
      method: 'GET',
      path: `/v1/sheds/${shedA}/sync`,
      queryStringParameters: { cursor: syncPage2.body.nextCursor as string },
      headers: { Authorization: `Bearer ${tokenA}` },
      useGatewayAuthorizer: true,
    });
    expect(caughtUp.statusCode).toBe(200);
    expect(caughtUp.body.changes).toEqual([]);
    expect(caughtUp.body.hasMore).toBe(false);

    // Ahead cursor -> 400.
    const aheadCursor = signSyncCursor(shedA, 9999, env.config.cursorHmacSecret);
    const aheadRes = await env.callApi({
      method: 'GET',
      path: `/v1/sheds/${shedA}/sync`,
      queryStringParameters: { cursor: aheadCursor },
      headers: { Authorization: `Bearer ${tokenA}` },
      useGatewayAuthorizer: true,
    });
    expect(aheadRes.statusCode).toBe(400);

    // Wrong-shed cursor -> 403.
    const wrongShedCursor = signSyncCursor(shedB, 0, env.config.cursorHmacSecret);
    const wrongShedRes = await env.callApi({
      method: 'GET',
      path: `/v1/sheds/${shedA}/sync`,
      queryStringParameters: { cursor: wrongShedCursor },
      headers: { Authorization: `Bearer ${tokenA}` },
      useGatewayAuthorizer: true,
    });
    expect(wrongShedRes.statusCode).toBe(403);
  });

  it('reports malformed INSERT missing incidentId in notifier stream stub and handles empty record arrays', async () => {
    const emptyRes = await handleNotifierStream({ Records: [] });
    expect(emptyRes.batchItemFailures).toEqual([]);

    const badStream: DynamoDBStreamEvent = {
      Records: [
        {
          eventID: 'rec-missing-id',
          eventName: 'INSERT',
          dynamodb: { NewImage: { state: { S: 'ALERT_PENDING' }, shedId: { S: 's-1' } } },
        },
      ],
    };
    const badRes = await handleNotifierStream(badStream);
    expect(badRes.batchItemFailures).toEqual([{ itemIdentifier: 'rec-missing-id' }]);
  });
});
