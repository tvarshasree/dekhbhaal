const SENSITIVE_KEYS = new Set([
  'authorization',
  'token',
  'devicetoken',
  'fcmtoken',
  'ownertoken',
  'refreshtoken',
  'devicerefreshtoken',
  'ownerrefreshtoken',
  'nextrefreshtokenhash',
  'recoverysecret',
  'private_key',
  'pairingcode',
  'code',
  'phone',
  'phonenumber',
]);

const BEARER_PATTERN = /\bBearer\s+[A-Za-z0-9._-]+/gi;

export function redactValue(value: unknown, depth = 0): unknown {
  if (depth > 6) return '[TRUNCATED]';
  if (typeof value === 'string') {
    return value.replace(BEARER_PATTERN, 'Bearer [REDACTED]');
  }
  if (Array.isArray(value)) {
    return value.map((item) => redactValue(item, depth + 1));
  }
  if (value !== null && typeof value === 'object') {
    const out: Record<string, unknown> = {};
    for (const [k, v] of Object.entries(value as Record<string, unknown>)) {
      if (SENSITIVE_KEYS.has(k.toLowerCase())) {
        out[k] = '[REDACTED]';
      } else {
        out[k] = redactValue(v, depth + 1);
      }
    }
    return out;
  }
  return value;
}

export type LogSink = (line: string) => void;

export class RedactingLogger {
  constructor(
    private readonly service: string,
    private readonly sink: LogSink = (line) => console.log(line),
  ) {}

  info(event: string, fields: Record<string, unknown> = {}): void {
    this.emit('INFO', event, fields);
  }

  warn(event: string, fields: Record<string, unknown> = {}): void {
    this.emit('WARN', event, fields);
  }

  error(event: string, fields: Record<string, unknown> = {}): void {
    this.emit('ERROR', event, fields);
  }

  private emit(level: string, event: string, fields: Record<string, unknown>): void {
    const payload = redactValue({
      ts: new Date().toISOString(),
      level,
      service: this.service,
      event,
      ...fields,
    });
    this.sink(JSON.stringify(payload));
  }
}

export const defaultLogger = new RedactingLogger('dekhbhaal-backend');
