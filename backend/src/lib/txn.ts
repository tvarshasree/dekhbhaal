import { TransactionCanceledException, type CancellationReason } from '@aws-sdk/client-dynamodb';
import { ApiError } from './errors';

export interface TxnRetryOptions {
  maxRetries?: number;
  baseDelayMs?: number;
  maxDelayMs?: number;
  /** Return true when CancellationReasons represent a transient lock/sequence conflict that should retry. */
  isRetryableCancel?: (reasons: CancellationReason[]) => boolean;
  sleep?: (ms: number) => Promise<void>;
}

const defaultSleep = (ms: number) => new Promise<void>((resolve) => setTimeout(resolve, ms));

const TRANSIENT_AWS_ERROR_NAMES = new Set([
  'ProvisionedThroughputExceededException',
  'RequestLimitExceeded',
  'ThrottlingException',
  'InternalServerError',
  'ServiceUnavailable',
]);

export function cancellationReasonsOf(err: unknown): CancellationReason[] | null {
  if (err instanceof TransactionCanceledException) {
    return err.CancellationReasons ?? [];
  }
  if (typeof err === 'object' && err !== null && (err as { name?: string }).name === 'TransactionCanceledException') {
    return (err as { CancellationReasons?: CancellationReason[] }).CancellationReasons ?? [];
  }
  return null;
}

export async function runTransactionWithRetry<T>(
  operation: (attempt: number) => Promise<T>,
  options: TxnRetryOptions = {},
): Promise<T> {
  const maxRetries = options.maxRetries ?? 5;
  const baseDelayMs = options.baseDelayMs ?? 25;
  const maxDelayMs = options.maxDelayMs ?? 400;
  const sleep = options.sleep ?? defaultSleep;

  for (let attempt = 0; ; attempt++) {
    try {
      return await operation(attempt);
    } catch (err) {
      const reasons = cancellationReasonsOf(err);
      if (reasons !== null) {
        const hasTransactionConflict = reasons.some((r) => r.Code === 'TransactionConflict');
        const callerRetryable = options.isRetryableCancel ? options.isRetryableCancel(reasons) : false;
        if (!hasTransactionConflict && !callerRetryable) {
          throw err;
        }
        if (attempt >= maxRetries) {
          throw new ApiError(409, 'CONFLICT', 'Concurrent transaction conflict after bounded retries.', true);
        }
      } else {
        const errName = (err as { name?: string })?.name ?? '';
        if (!TRANSIENT_AWS_ERROR_NAMES.has(errName)) {
          throw err;
        }
        if (attempt >= maxRetries) {
          throw new ApiError(503, 'DEPENDENCY_UNAVAILABLE', 'Database temporarily unavailable.', true, undefined, 2);
        }
      }

      const cap = Math.min(maxDelayMs, baseDelayMs * 2 ** attempt);
      const jitterMs = Math.max(1, Math.floor(cap * (0.5 + Math.random() * 0.5)));
      await sleep(jitterMs);
    }
  }
}
