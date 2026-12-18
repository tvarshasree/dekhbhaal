import { GetCommand, PutCommand, UpdateCommand, type DynamoDBDocumentClient } from '@aws-sdk/lib-dynamodb';
import { sha256Hex } from './crypto';
import { ApiError } from './errors';

export const JOIN_WINDOW_SECONDS = 15 * 60;
export const MAX_IP_FAILED_JOINS = 5;
export const MAX_GLOBAL_FAILED_JOINS = 50;

interface RateLimitRow {
  key: string;
  count: number;
  windowStartEpoch: number;
  expiresAtEpoch: number;
}

export class JoinRateLimiter {
  constructor(
    private readonly doc: DynamoDBDocumentClient,
    private readonly tableName: string,
    private readonly nowEpoch: () => number = () => Math.floor(Date.now() / 1000),
  ) {}

  async assertAllowed(sourceIp: string): Promise<void> {
    const now = this.nowEpoch();
    const ipKey = this.ipKey(sourceIp);
    await this.checkKey(ipKey, MAX_IP_FAILED_JOINS, now);
    await this.checkKey('join#global', MAX_GLOBAL_FAILED_JOINS, now);
  }

  async recordFailure(sourceIp: string): Promise<void> {
    const now = this.nowEpoch();
    await this.incrementKey(this.ipKey(sourceIp), now);
    await this.incrementKey('join#global', now);
  }

  private ipKey(sourceIp: string): string {
    return `join#ip#${sha256Hex(sourceIp || 'unknown')}`;
  }

  private async checkKey(key: string, limit: number, now: number): Promise<void> {
    const res = await this.doc.send(new GetCommand({ TableName: this.tableName, Key: { key } }));
    const item = res.Item as RateLimitRow | undefined;
    if (!item) return;
    if (now - item.windowStartEpoch >= JOIN_WINDOW_SECONDS) return;
    if (item.count >= limit) {
      const retryAfter = Math.max(1, item.windowStartEpoch + JOIN_WINDOW_SECONDS - now);
      throw new ApiError(429, 'RATE_LIMITED', 'Too many failed join attempts.', true, undefined, retryAfter);
    }
  }

  private async incrementKey(key: string, now: number): Promise<void> {
    const windowCutoff = now - JOIN_WINDOW_SECONDS;
    try {
      await this.doc.send(
        new UpdateCommand({
          TableName: this.tableName,
          Key: { key },
          UpdateExpression: 'SET #count = #count + :one, expiresAtEpoch = :exp',
          ConditionExpression: 'attribute_exists(#key) AND windowStartEpoch > :cutoff',
          ExpressionAttributeNames: { '#count': 'count', '#key': 'key' },
          ExpressionAttributeValues: {
            ':one': 1,
            ':exp': now + JOIN_WINDOW_SECONDS,
            ':cutoff': windowCutoff,
          },
        }),
      );
    } catch {
      await this.doc.send(
        new PutCommand({
          TableName: this.tableName,
          Item: {
            key,
            count: 1,
            windowStartEpoch: now,
            expiresAtEpoch: now + JOIN_WINDOW_SECONDS,
          },
        }),
      );
    }
  }
}
