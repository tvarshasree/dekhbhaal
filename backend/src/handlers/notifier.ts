import type { DynamoDBBatchResponse, DynamoDBStreamEvent } from 'aws-lambda';
import { defaultLogger, type RedactingLogger } from '../lib/logger';

export interface NotifierDeps {
  logger?: RedactingLogger;
  /** In P0-4 stub, onRecord is a no-op; tests can inject per-record failure behavior. */
  onAlertPendingInsert?: (incidentId: string, shedId: string) => Promise<void>;
}

/**
 * P0-4 non-sending stream stub.
 * - Handles INSERT events only.
 * - Skips AWAITING_INTERRUPTION placeholder incidents.
 * - Sends zero FCM notifications.
 * - Reports exact `record.eventID` in `batchItemFailures` for any record that throws.
 */
export async function handleNotifierStream(
  event: DynamoDBStreamEvent,
  deps: NotifierDeps = {},
): Promise<DynamoDBBatchResponse> {
  const logger = deps.logger ?? defaultLogger;
  const failures: Array<{ itemIdentifier: string }> = [];

  for (const record of event.Records ?? []) {
    const eventId = record.eventID;
    if (!eventId) continue;

    try {
      if (record.eventName !== 'INSERT') continue;
      const newImage = record.dynamodb?.NewImage;
      const incidentId = newImage?.incidentId?.S ?? record.dynamodb?.Keys?.incidentId?.S;
      const state = newImage?.state?.S;
      const shedId = newImage?.shedId?.S ?? '';

      if (!incidentId) {
        throw new Error('Missing incidentId in stream INSERT record');
      }

      // Placeholder incidents in AWAITING_INTERRUPTION must never trigger notifications or escalation.
      if (state !== 'ALERT_PENDING') {
        logger.info('notifier_stub_skipped_state', { eventId, incidentId, shedId, state });
        continue;
      }

      if (deps.onAlertPendingInsert) {
        await deps.onAlertPendingInsert(incidentId, shedId);
      }

      logger.info('notifier_stub_insert_observed', { eventId, incidentId, shedId, state });
    } catch (err) {
      logger.error('notifier_stub_record_failed', {
        eventId,
        errorMessage: (err as Error)?.message,
      });
      failures.push({ itemIdentifier: eventId });
    }
  }

  return { batchItemFailures: failures };
}

export const handler = async (event: DynamoDBStreamEvent) => handleNotifierStream(event);
