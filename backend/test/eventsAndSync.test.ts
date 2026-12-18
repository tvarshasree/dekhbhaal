import { GetCommand, QueryCommand, UpdateCommand } from '@aws-sdk/lib-dynamodb';
import { afterAll, beforeAll, describe, expect, it } from 'vitest';
import { SHED_CHANGES_RETENTION_SECONDS, signPageToken } from '../src/lib/cursor';
import { createTestEnv, type TestEnv } from './helpers/ddbTestEnv';

describe('P0-4 Event Ingestion, Out-of-Order Placeholders, Partial Batches, and Cursor Sync', () => {
  let env: TestEnv;
  let shedId: string;
  let ownerToken: string;
  let caretakerToken: string;

  beforeAll(async () => {
    env = await createTestEnv();
    const setup = await env.callApi({
      method: 'POST',
      path: '/v1/setup/shed',
      headers: { 'Idempotency-Key': 'events-suite-setup-1' },
      body: { farmName: 'Poultry Hub', shedName: 'Broiler 1', ownerName: 'Anita', language: 'en' },
    });
    shedId = setup.body.shedId as string;
    ownerToken = setup.body.deviceToken as string;
    const ownerSessionToken = setup.body.ownerToken as string;

    const codeRes = await env.callApi({
      method: 'POST',
      path: `/v1/sheds/${shedId}/pairing-code`,
      headers: { Authorization: `Bearer ${ownerSessionToken}` },
      useGatewayAuthorizer: true,
      body: { rank: 'PRIMARY' },
    });
    const joinRes = await env.callApi({
      method: 'POST',
      path: '/v1/caretakers/join',
      body: { pairingCode: codeRes.body.code, name: 'Caretaker', language: 'hi' },
    });
    expect(joinRes.statusCode).toBe(201);
    caretakerToken = joinRes.body.deviceToken as string;
  });

  afterAll(async () => {
    await env.cleanup();
  });

  it('guarantees permanent eventId idempotency beyond 10 minutes without incrementing syncSeq', async () => {
    const occurredAt = new Date(env.nowMs - 5000).toISOString();
    const first = await env.callApi({
      method: 'POST',
      path: `/v1/sheds/${shedId}/events/batch`,
      headers: { Authorization: `Bearer ${ownerToken}` },
      useGatewayAuthorizer: true,
      body: {
        events: [
          {
            eventId: 'evt-perm-idemp-1',
            incidentId: 'inc_perm_idemp_1',
            type: 'POSSIBLE_POWER_INTERRUPTION',
            occurredAt,
            batteryPct: 82,
          },
        ],
      },
    });
    expect(first.statusCode).toBe(200);
    const results1 = first.body.results as Array<{ eventId: string; status: string; incident?: { incidentId: string } }>;
    expect(results1[0].status).toBe('accepted');
    const incidentId = results1[0].incident!.incidentId;

    const shedBefore = (await env.doc.send(new GetCommand({ TableName: env.config.shedsTable, Key: { shedId } }))).Item!;
    const seqBefore = shedBefore.syncSeq as number;

    // Simulate > 10 minutes later (1 hour later) — still returns duplicate and keeps syncSeq untouched.
    env.advanceSec(3600);
    const replay = await env.callApi({
      method: 'POST',
      path: `/v1/sheds/${shedId}/events/batch`,
      headers: { Authorization: `Bearer ${ownerToken}` },
      useGatewayAuthorizer: true,
      body: {
        events: [
          {
            eventId: 'evt-perm-idemp-1',
            incidentId: 'inc_perm_idemp_1',
            type: 'POSSIBLE_POWER_INTERRUPTION',
            occurredAt,
            batteryPct: 82,
          },
        ],
      },
    });
    expect(replay.statusCode).toBe(200);
    const results2 = replay.body.results as Array<{ eventId: string; status: string; incident?: { incidentId: string } }>;
    expect(results2[0]).toMatchObject({
      eventId: 'evt-perm-idemp-1',
      status: 'duplicate',
      incident: { incidentId, state: 'ALERT_PENDING' },
    });

    const shedAfter = (await env.doc.send(new GetCommand({ TableName: env.config.shedsTable, Key: { shedId } }))).Item!;
    expect(shedAfter.syncSeq).toBe(seqBefore);
  });

  it('reconciles out-of-order CHARGING_RESUMED placeholder, excludes from alertPending-index, handles duplicate resumed, and preserves ACKNOWLEDGED/RESOLVED', async () => {
    const incidentA = 'inc_ooo_reconcile_1';
    const resumedEarlier = new Date(env.nowMs - 40_000).toISOString();
    const resumedLater = new Date(env.nowMs - 20_000).toISOString();
    const interruptionAt = new Date(env.nowMs - 60_000).toISOString();

    // 1. CHARGING_RESUMED arrives first -> AWAITING_INTERRUPTION placeholder.
    const res1 = await env.callApi({
      method: 'POST',
      path: `/v1/sheds/${shedId}/events/batch`,
      headers: { Authorization: `Bearer ${ownerToken}` },
      useGatewayAuthorizer: true,
      body: {
        events: [
          {
            eventId: 'evt-ooo-resumed-1',
            incidentId: incidentA,
            type: 'CHARGING_RESUMED',
            occurredAt: resumedEarlier,
          },
          {
            eventId: 'evt-ooo-resumed-dup-2',
            incidentId: incidentA,
            type: 'CHARGING_RESUMED',
            occurredAt: resumedLater,
          },
        ],
      },
    });
    expect(res1.statusCode).toBe(200);
    expect((res1.body.results as Array<{ status: string }>).map((r) => r.status)).toEqual(['accepted', 'accepted']);

    const placeholder = (
      await env.doc.send(new GetCommand({ TableName: env.config.incidentsTable, Key: { incidentId: incidentA } }))
    ).Item!;
    expect(placeholder.state).toBe('AWAITING_INTERRUPTION');
    expect(placeholder.placeholder).toBe(true);
    expect(placeholder.chargingResumedAt).toBe(resumedEarlier); // earliest preserved!
    expect(placeholder.alertPending).toBeUndefined();
    expect(placeholder.dueBucket).toBeUndefined();

    // Confirm alertPending-index does NOT include placeholder incidentA.
    const alertPendingRows = await env.doc.send(
      new QueryCommand({
        TableName: env.config.incidentsTable,
        IndexName: 'alertPending-index',
        KeyConditionExpression: 'alertPending = :ap',
        ExpressionAttributeValues: { ':ap': 'PENDING' },
      }),
    );
    const pendingIds = (alertPendingRows.Items ?? []).map((i) => i.incidentId as string);
    expect(pendingIds).not.toContain(incidentA);

    // Caretaker can inspect placeholder via GET /incidents/{id}.
    const inspectPlaceholder = await env.callApi({
      method: 'GET',
      path: `/v1/incidents/${incidentA}`,
      headers: { Authorization: `Bearer ${caretakerToken}` },
      useGatewayAuthorizer: true,
    });
    expect(inspectPlaceholder.statusCode).toBe(200);
    expect((inspectPlaceholder.body.incident as { state: string }).state).toBe('AWAITING_INTERRUPTION');

    // 2. Late POSSIBLE_POWER_INTERRUPTION arrives -> reconciles same incident to ALERT_PENDING with device occurredAt & frozen plan.
    const reconcile = await env.callApi({
      method: 'POST',
      path: `/v1/sheds/${shedId}/events/batch`,
      headers: { Authorization: `Bearer ${ownerToken}` },
      useGatewayAuthorizer: true,
      body: {
        events: [
          {
            eventId: 'evt-ooo-interrupt-1',
            incidentId: incidentA,
            type: 'POSSIBLE_POWER_INTERRUPTION',
            occurredAt: interruptionAt,
          },
        ],
      },
    });
    expect(reconcile.statusCode).toBe(200);
    expect((reconcile.body.results as Array<{ incident: { incidentId: string; state: string } }>)[0].incident).toEqual({
      incidentId: incidentA,
      state: 'ALERT_PENDING',
    });

    const reconciledRow = (
      await env.doc.send(new GetCommand({ TableName: env.config.incidentsTable, Key: { incidentId: incidentA } }))
    ).Item!;
    expect(reconciledRow.placeholder).toBe(false);
    expect(reconciledRow.openedAt).toBe(interruptionAt);
    expect(reconciledRow.chargingResumedAt).toBe(resumedEarlier);
    expect(reconciledRow.alertPending).toBe('PENDING');
    expect(Array.isArray((reconciledRow.alertPlan as { steps: unknown[] }).steps)).toBe(true);

    // 3. Another placeholder incident already RESOLVED stays RESOLVED when late interruption arrives.
    const incidentB = 'inc_ooo_resolved_2';
    await env.callApi({
      method: 'POST',
      path: `/v1/sheds/${shedId}/events/batch`,
      headers: { Authorization: `Bearer ${ownerToken}` },
      useGatewayAuthorizer: true,
      body: {
        events: [
          {
            eventId: 'evt-ooo-b-resumed',
            incidentId: incidentB,
            type: 'CHARGING_RESUMED',
            occurredAt: new Date(env.nowMs - 15_000).toISOString(),
          },
        ],
      },
    });
    await env.doc.send(
      new UpdateCommand({
        TableName: env.config.incidentsTable,
        Key: { incidentId: incidentB },
        UpdateExpression: 'SET #st = :res, resolvedAt = :rat',
        ExpressionAttributeNames: { '#st': 'state' },
        ExpressionAttributeValues: { ':res': 'RESOLVED', ':rat': new Date(env.nowMs - 10_000).toISOString() },
      }),
    );

    const lateOnResolved = await env.callApi({
      method: 'POST',
      path: `/v1/sheds/${shedId}/events/batch`,
      headers: { Authorization: `Bearer ${ownerToken}` },
      useGatewayAuthorizer: true,
      body: {
        events: [
          {
            eventId: 'evt-ooo-b-interrupt',
            incidentId: incidentB,
            type: 'POSSIBLE_POWER_INTERRUPTION',
            occurredAt: new Date(env.nowMs - 30_000).toISOString(),
          },
        ],
      },
    });
    expect(lateOnResolved.statusCode).toBe(200);
    expect((lateOnResolved.body.results as Array<{ incident: { state: string } }>)[0].incident.state).toBe('RESOLVED');

    const rowB = (
      await env.doc.send(new GetCommand({ TableName: env.config.incidentsTable, Key: { incidentId: incidentB } }))
    ).Item!;
    expect(rowB.state).toBe('RESOLVED');
    expect(rowB.alertPending).toBeUndefined();

    // 4. Placeholder whose interruption is missing stays inspectable even when > 15m old without auto-closing.
    const incidentMissing = 'inc_missing_interruption_3';
    await env.callApi({
      method: 'POST',
      path: `/v1/sheds/${shedId}/events/batch`,
      headers: { Authorization: `Bearer ${ownerToken}` },
      useGatewayAuthorizer: true,
      body: {
        events: [
          {
            eventId: 'evt-missing-int-resumed',
            incidentId: incidentMissing,
            type: 'CHARGING_RESUMED',
            occurredAt: new Date(env.nowMs - 5_000).toISOString(),
          },
        ],
      },
    });
    env.advanceSec(20 * 60);
    const getMissing = await env.callApi({
      method: 'GET',
      path: `/v1/incidents/${incidentMissing}`,
      headers: { Authorization: `Bearer ${caretakerToken}` },
      useGatewayAuthorizer: true,
    });
    expect(getMissing.statusCode).toBe(200);
    expect((getMissing.body.incident as { state: string }).state).toBe('AWAITING_INTERRUPTION');
  });

  it('returns per-event mixed accepted/rejected partial batch results and creates gap-free ShedChanges under concurrency', async () => {
    const validOccurred = new Date(env.nowMs - 5000).toISOString();

    // Batch with 1 valid event and 1 rejected event (invalid occurredAt) -> 200 with per-event status.
    const mixed = await env.callApi({
      method: 'POST',
      path: `/v1/sheds/${shedId}/events/batch`,
      headers: { Authorization: `Bearer ${ownerToken}` },
      useGatewayAuthorizer: true,
      body: {
        events: [
          {
            eventId: 'evt-mix-valid-1',
            incidentId: 'inc_mix_1',
            type: 'POSSIBLE_POWER_INTERRUPTION',
            occurredAt: validOccurred,
          },
          {
            eventId: 'evt-mix-bad-2',
            incidentId: 'inc_mix_2',
            type: 'POSSIBLE_POWER_INTERRUPTION',
            occurredAt: 'not-an-iso-timestamp',
          },
        ],
      },
    });
    expect(mixed.statusCode).toBe(200);
    const mixedResults = mixed.body.results as Array<{ eventId: string; status: string; error?: { code: string } }>;
    expect(mixedResults[0]).toMatchObject({ eventId: 'evt-mix-valid-1', status: 'accepted' });
    expect(mixedResults[1]).toMatchObject({ eventId: 'evt-mix-bad-2', status: 'rejected' });

    // Retrying with the already committed event + fixed second event -> duplicate + accepted (never duplicates incident).
    const retryFixed = await env.callApi({
      method: 'POST',
      path: `/v1/sheds/${shedId}/events/batch`,
      headers: { Authorization: `Bearer ${ownerToken}` },
      useGatewayAuthorizer: true,
      body: {
        events: [
          {
            eventId: 'evt-mix-valid-1',
            incidentId: 'inc_mix_1',
            type: 'POSSIBLE_POWER_INTERRUPTION',
            occurredAt: validOccurred,
          },
          {
            eventId: 'evt-mix-bad-2',
            incidentId: 'inc_mix_2',
            type: 'POSSIBLE_POWER_INTERRUPTION',
            occurredAt: new Date(env.nowMs - 2000).toISOString(),
          },
        ],
      },
    });
    expect(retryFixed.statusCode).toBe(200);
    const fixedResults = retryFixed.body.results as Array<{ eventId: string; status: string }>;
    expect(fixedResults.map((r) => r.status)).toEqual(['duplicate', 'accepted']);

    // Fire 5 concurrent event batches against the same shed -> transaction retries resolve cleanly with gap-free syncSeq.
    const seqBefore = (await env.doc.send(new GetCommand({ TableName: env.config.shedsTable, Key: { shedId } }))).Item!
      .syncSeq as number;

    const concurrentBatches = await Promise.all(
      [1, 2, 3, 4, 5].map((n) =>
        env.callApi({
          method: 'POST',
          path: `/v1/sheds/${shedId}/events/batch`,
          headers: { Authorization: `Bearer ${ownerToken}` },
          useGatewayAuthorizer: true,
          body: {
            events: [
              {
                eventId: `evt-conc-${n}`,
                incidentId: `inc_conc_${n}`,
                type: 'POSSIBLE_POWER_INTERRUPTION',
                occurredAt: new Date(env.nowMs - n * 1000).toISOString(),
              },
            ],
          },
        }),
      ),
    );
    expect(concurrentBatches.every((b) => b.statusCode === 200)).toBe(true);

    const changesRes = await env.doc.send(
      new QueryCommand({
        TableName: env.config.shedChangesTable,
        KeyConditionExpression: 'shedId = :s AND seq > :before',
        ExpressionAttributeValues: { ':s': shedId, ':before': seqBefore },
        ScanIndexForward: true,
      }),
    );
    const seqs = (changesRes.Items ?? []).map((c) => c.seq as number);
    expect(seqs).toEqual([seqBefore + 1, seqBefore + 2, seqBefore + 3, seqBefore + 4, seqBefore + 5]);
  });

  it('paginates with signed HMAC pageToken, rejects tampered/wrong-shed/expired tokens, and returns 410 CURSOR_EXPIRED beyond 30 days even if ShedChanges still exist', async () => {
    // 1. Page through incidents (limit=2).
    const page1 = await env.callApi({
      method: 'GET',
      path: `/v1/sheds/${shedId}/incidents`,
      queryStringParameters: { limit: '2' },
      headers: { Authorization: `Bearer ${caretakerToken}` },
      useGatewayAuthorizer: true,
    });
    expect(page1.statusCode).toBe(200);
    expect((page1.body.incidents as unknown[]).length).toBe(2);
    const pageToken = page1.body.nextPageToken as string;
    expect(typeof pageToken).toBe('string');

    const page2 = await env.callApi({
      method: 'GET',
      path: `/v1/sheds/${shedId}/incidents`,
      queryStringParameters: { limit: '2', pageToken },
      headers: { Authorization: `Bearer ${caretakerToken}` },
      useGatewayAuthorizer: true,
    });
    expect(page2.statusCode).toBe(200);
    expect((page2.body.incidents as unknown[]).length).toBeGreaterThan(0);

    // Tampered pageToken -> 400.
    const tampered = `${pageToken.slice(0, -1)}${pageToken.endsWith('a') ? 'b' : 'a'}`;
    const tamperedRes = await env.callApi({
      method: 'GET',
      path: `/v1/sheds/${shedId}/incidents`,
      queryStringParameters: { limit: '2', pageToken: tampered },
      headers: { Authorization: `Bearer ${caretakerToken}` },
      useGatewayAuthorizer: true,
    });
    expect(tamperedRes.statusCode).toBe(400);

    // Token signed for another shed -> 400.
    const foreignToken = signPageToken(
      's_different_shed',
      { incidentId: 'x', shedId: 's_different_shed', openedAt: '2026-12-18T00:00:00.000Z' },
      env.config.cursorHmacSecret,
      Math.floor(env.nowMs / 1000),
    );
    const crossShedPage = await env.callApi({
      method: 'GET',
      path: `/v1/sheds/${shedId}/incidents`,
      queryStringParameters: { pageToken: foreignToken },
      headers: { Authorization: `Bearer ${caretakerToken}` },
      useGatewayAuthorizer: true,
    });
    expect(crossShedPage.statusCode).toBe(403);

    // Token older than 24h -> 400.
    const expiredPageToken = signPageToken(
      shedId,
      { incidentId: 'x', shedId, openedAt: '2026-12-18T00:00:00.000Z' },
      env.config.cursorHmacSecret,
      Math.floor(env.nowMs / 1000) - 25 * 60 * 60,
    );
    const expiredPage = await env.callApi({
      method: 'GET',
      path: `/v1/sheds/${shedId}/incidents`,
      queryStringParameters: { pageToken: expiredPageToken },
      headers: { Authorization: `Bearer ${caretakerToken}` },
      useGatewayAuthorizer: true,
    });
    expect(expiredPage.statusCode).toBe(400);

    // 2. Sync snapshot -> cursor -> new event -> incremental change.
    const initialSync = await env.callApi({
      method: 'GET',
      path: `/v1/sheds/${shedId}/sync`,
      headers: { Authorization: `Bearer ${caretakerToken}` },
      useGatewayAuthorizer: true,
    });
    expect(initialSync.statusCode).toBe(200);
    const cursor1 = initialSync.body.nextCursor as string;

    await env.callApi({
      method: 'POST',
      path: `/v1/sheds/${shedId}/events/batch`,
      headers: { Authorization: `Bearer ${ownerToken}` },
      useGatewayAuthorizer: true,
      body: {
        events: [
          {
            eventId: 'evt-after-sync-1',
            incidentId: 'inc_after_sync_1',
            type: 'POSSIBLE_POWER_INTERRUPTION',
            occurredAt: new Date(env.nowMs - 1000).toISOString(),
          },
        ],
      },
    });

    const deltaSync = await env.callApi({
      method: 'GET',
      path: `/v1/sheds/${shedId}/sync`,
      queryStringParameters: { cursor: cursor1 },
      headers: { Authorization: `Bearer ${caretakerToken}` },
      useGatewayAuthorizer: true,
    });
    expect(deltaSync.statusCode).toBe(200);
    expect((deltaSync.body.changes as unknown[]).length).toBe(1);

    // Advance 20 days and refresh caretakerToken so the token remains valid past day 30,
    // then advance 11 more days (31 days since cursor1 was emitted): DynamoDB Local still retains ShedChanges physically,
    // yet handleSyncChanges enforces retained-history age and returns 410 CURSOR_EXPIRED!
    env.advanceSec(SHED_CHANGES_RETENTION_SECONDS - 10 * 24 * 60 * 60);
    const refreshed = await env.callApi({
      method: 'POST',
      path: '/v1/devices/refresh',
      headers: { Authorization: `Bearer ${caretakerToken}` },
      useGatewayAuthorizer: true,
      body: { refreshOpId: 'sync-cursor-expiry-refresh' },
    });
    expect(refreshed.statusCode).toBe(200);
    caretakerToken = refreshed.body.deviceToken as string;

    env.advanceSec(10 * 24 * 60 * 60 + 10);
    const expiredSync = await env.callApi({
      method: 'GET',
      path: `/v1/sheds/${shedId}/sync`,
      queryStringParameters: { cursor: cursor1 },
      headers: { Authorization: `Bearer ${caretakerToken}` },
      useGatewayAuthorizer: true,
    });
    expect(expiredSync.statusCode).toBe(410);
    expect((expiredSync.body.error as { code: string }).code).toBe('CURSOR_EXPIRED');

    // Full snapshot recovery without cursor still works cleanly.
    const fullRecovery = await env.callApi({
      method: 'GET',
      path: `/v1/sheds/${shedId}/sync`,
      headers: { Authorization: `Bearer ${caretakerToken}` },
      useGatewayAuthorizer: true,
    });
    expect(fullRecovery.statusCode).toBe(200);
    expect(Array.isArray(fullRecovery.body.snapshot)).toBe(true);
  });
});
