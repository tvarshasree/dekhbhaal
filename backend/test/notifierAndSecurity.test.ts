import type { DynamoDBStreamEvent } from 'aws-lambda';
import { describe, expect, it } from 'vitest';
import { handleNotifierStream } from '../src/handlers/notifier';
import { RedactingLogger } from '../src/lib/logger';
import { runTransactionWithRetry } from '../src/lib/txn';

describe('P0-4 Notifier Stream Stub, Transaction Retries, and Log Redaction', () => {
  it('skips AWAITING_INTERRUPTION placeholders and returns exact failing record eventID in batchItemFailures', async () => {
    const logs: string[] = [];
    const logger = new RedactingLogger('notifier-test', (line) => logs.push(line));
    const observedAlertPending: string[] = [];

    const streamEvent: DynamoDBStreamEvent = {
      Records: [
        {
          eventID: 'stream-rec-modify',
          eventName: 'MODIFY',
          dynamodb: { NewImage: { incidentId: { S: 'inc_mod' }, state: { S: 'ALERT_PENDING' }, shedId: { S: 's_1' } } },
        },
        {
          eventID: 'stream-rec-placeholder',
          eventName: 'INSERT',
          dynamodb: {
            NewImage: { incidentId: { S: 'inc_placeholder' }, state: { S: 'AWAITING_INTERRUPTION' }, shedId: { S: 's_1' } },
          },
        },
        {
          eventID: 'stream-rec-ok',
          eventName: 'INSERT',
          dynamodb: { NewImage: { incidentId: { S: 'inc_ok' }, state: { S: 'ALERT_PENDING' }, shedId: { S: 's_1' } } },
        },
        {
          eventID: 'stream-rec-fail',
          eventName: 'INSERT',
          dynamodb: { NewImage: { incidentId: { S: 'inc_boom' }, state: { S: 'ALERT_PENDING' }, shedId: { S: 's_1' } } },
        },
      ],
    };

    const response = await handleNotifierStream(streamEvent, {
      logger,
      onAlertPendingInsert: async (incidentId) => {
        if (incidentId === 'inc_boom') {
          throw new Error('Injected transient downstream failure');
        }
        observedAlertPending.push(incidentId);
      },
    });

    expect(observedAlertPending).toEqual(['inc_ok']);
    expect(response.batchItemFailures).toEqual([{ itemIdentifier: 'stream-rec-fail' }]);
    expect(logs.some((l) => l.includes('notifier_stub_skipped_state'))).toBe(true);
  });

  it('redacts sensitive tokens, secrets, pairing codes, and Authorization headers', () => {
    const lines: string[] = [];
    const logger = new RedactingLogger('sec-test', (line) => lines.push(line));

    logger.warn('sensitive_event', {
      authorization: 'Bearer db_super_secret_token_xyz',
      deviceToken: 'db_raw_device_token',
      fcmToken: 'fcm_registration_secret',
      recoverySecret: 'very-secret-recovery-phrase',
      pairingCode: '482910',
      phoneNumber: '+919876543210',
      safeField: 'shed_A',
      nested: {
        message: 'Caller sent Bearer another_secret_token_123 in header',
      },
    });

    expect(lines.length).toBe(1);
    const line = lines[0];
    expect(line).not.toContain('db_super_secret_token_xyz');
    expect(line).not.toContain('db_raw_device_token');
    expect(line).not.toContain('fcm_registration_secret');
    expect(line).not.toContain('very-secret-recovery-phrase');
    expect(line).not.toContain('482910');
    expect(line).not.toContain('+919876543210');
    expect(line).not.toContain('another_secret_token_123');
    expect(line).toContain('shed_A');
    expect(line).toContain('[REDACTED]');
  });

  it('retries TransactionConflict up to maxRetries and returns 409/503 cleanly when exhausted', async () => {
    let attempts = 0;
    const conflictErr = Object.assign(new Error('TransactionCancelledException'), {
      name: 'TransactionCanceledException',
      CancellationReasons: [{ Code: 'TransactionConflict' }],
    });

    const recovered = await runTransactionWithRetry(
      async () => {
        attempts++;
        if (attempts < 3) throw conflictErr;
        return 'ok';
      },
      { maxRetries: 5, baseDelayMs: 1, maxDelayMs: 2, sleep: async () => undefined },
    );
    expect(recovered).toBe('ok');
    expect(attempts).toBe(3);

    await expect(
      runTransactionWithRetry(
        async () => {
          throw conflictErr;
        },
        { maxRetries: 2, baseDelayMs: 1, maxDelayMs: 2, sleep: async () => undefined },
      ),
    ).rejects.toMatchObject({
      statusCode: 409,
      code: 'CONFLICT',
      retryable: true,
    });

    const transientErr = Object.assign(new Error('ProvisionedThroughputExceededException'), {
      name: 'ProvisionedThroughputExceededException',
    });
    await expect(
      runTransactionWithRetry(
        async () => {
          throw transientErr;
        },
        { maxRetries: 1, baseDelayMs: 1, maxDelayMs: 2, sleep: async () => undefined },
      ),
    ).rejects.toMatchObject({
      statusCode: 503,
      code: 'DEPENDENCY_UNAVAILABLE',
      retryable: true,
    });
  });
});
