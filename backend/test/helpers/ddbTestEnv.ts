import {
  CreateTableCommand,
  DeleteTableCommand,
  type CreateTableCommandInput,
  type DynamoDBClient,
} from '@aws-sdk/client-dynamodb';
import type { DynamoDBDocumentClient } from '@aws-sdk/lib-dynamodb';
import type {
  APIGatewayProxyEventV2,
  APIGatewayProxyStructuredResultV2,
  APIGatewayRequestAuthorizerEventV2,
} from 'aws-lambda';
import { routeApiEvent } from '../../src/handlers/api';
import { authorizeEvent } from '../../src/handlers/authorizer';
import { loadConfig, type BackendConfig } from '../../src/lib/config';
import { newId } from '../../src/lib/crypto';
import { createDynamoClients } from '../../src/lib/dynamo';
import { RedactingLogger } from '../../src/lib/logger';

export const DYNAMO_ENDPOINT = process.env.DYNAMODB_ENDPOINT || 'http://127.0.0.1:8000';

export interface TestEnv {
  config: BackendConfig;
  raw: DynamoDBClient;
  doc: DynamoDBDocumentClient;
  nowMs: number;
  setNowMs: (ms: number) => void;
  advanceSec: (seconds: number) => void;
  logs: string[];
  logger: RedactingLogger;
  callApi: (req: ApiCallRequest) => Promise<{ statusCode: number; body: Record<string, unknown>; raw: APIGatewayProxyStructuredResultV2 }>;
  callAuthorizer: (authHeader: string | undefined, path?: string) => Promise<{ isAuthorized: boolean; context?: Record<string, string> }>;
  cleanup: () => Promise<void>;
}

export interface ApiCallRequest {
  method: string;
  path: string;
  headers?: Record<string, string>;
  body?: unknown;
  queryStringParameters?: Record<string, string>;
  sourceIp?: string;
  useGatewayAuthorizer?: boolean;
}

function tableDefinitions(config: BackendConfig): CreateTableCommandInput[] {
  return [
    {
      TableName: config.shedsTable,
      BillingMode: 'PAY_PER_REQUEST',
      AttributeDefinitions: [{ AttributeName: 'shedId', AttributeType: 'S' }],
      KeySchema: [{ AttributeName: 'shedId', KeyType: 'HASH' }],
    },
    {
      TableName: config.setupIdempotencyTable,
      BillingMode: 'PAY_PER_REQUEST',
      AttributeDefinitions: [{ AttributeName: 'setupKey', AttributeType: 'S' }],
      KeySchema: [{ AttributeName: 'setupKey', KeyType: 'HASH' }],
    },
    {
      TableName: config.usersTable,
      BillingMode: 'PAY_PER_REQUEST',
      AttributeDefinitions: [
        { AttributeName: 'userId', AttributeType: 'S' },
        { AttributeName: 'shedId', AttributeType: 'S' },
      ],
      KeySchema: [{ AttributeName: 'userId', KeyType: 'HASH' }],
      GlobalSecondaryIndexes: [
        {
          IndexName: 'shedId-index',
          KeySchema: [{ AttributeName: 'shedId', KeyType: 'HASH' }],
          Projection: { ProjectionType: 'ALL' },
        },
      ],
    },
    {
      TableName: config.devicesTable,
      BillingMode: 'PAY_PER_REQUEST',
      AttributeDefinitions: [
        { AttributeName: 'deviceId', AttributeType: 'S' },
        { AttributeName: 'currentTokenHash', AttributeType: 'S' },
        { AttributeName: 'previousTokenHash', AttributeType: 'S' },
      ],
      KeySchema: [{ AttributeName: 'deviceId', KeyType: 'HASH' }],
      GlobalSecondaryIndexes: [
        {
          IndexName: 'currentTokenHash-index',
          KeySchema: [{ AttributeName: 'currentTokenHash', KeyType: 'HASH' }],
          Projection: { ProjectionType: 'ALL' },
        },
        {
          IndexName: 'previousTokenHash-index',
          KeySchema: [{ AttributeName: 'previousTokenHash', KeyType: 'HASH' }],
          Projection: { ProjectionType: 'ALL' },
        },
      ],
    },
    {
      TableName: config.ownerSessionsTable,
      BillingMode: 'PAY_PER_REQUEST',
      AttributeDefinitions: [
        { AttributeName: 'ownerCredentialId', AttributeType: 'S' },
        { AttributeName: 'currentTokenHash', AttributeType: 'S' },
        { AttributeName: 'previousTokenHash', AttributeType: 'S' },
      ],
      KeySchema: [{ AttributeName: 'ownerCredentialId', KeyType: 'HASH' }],
      GlobalSecondaryIndexes: [
        {
          IndexName: 'currentTokenHash-index',
          KeySchema: [{ AttributeName: 'currentTokenHash', KeyType: 'HASH' }],
          Projection: { ProjectionType: 'ALL' },
        },
        {
          IndexName: 'previousTokenHash-index',
          KeySchema: [{ AttributeName: 'previousTokenHash', KeyType: 'HASH' }],
          Projection: { ProjectionType: 'ALL' },
        },
      ],
    },
    {
      TableName: config.pairingCodesTable,
      BillingMode: 'PAY_PER_REQUEST',
      AttributeDefinitions: [{ AttributeName: 'code', AttributeType: 'S' }],
      KeySchema: [{ AttributeName: 'code', KeyType: 'HASH' }],
    },
    {
      TableName: config.rateLimitsTable,
      BillingMode: 'PAY_PER_REQUEST',
      AttributeDefinitions: [{ AttributeName: 'key', AttributeType: 'S' }],
      KeySchema: [{ AttributeName: 'key', KeyType: 'HASH' }],
    },
    {
      TableName: config.eventsTable,
      BillingMode: 'PAY_PER_REQUEST',
      AttributeDefinitions: [
        { AttributeName: 'eventId', AttributeType: 'S' },
        { AttributeName: 'incidentId', AttributeType: 'S' },
      ],
      KeySchema: [{ AttributeName: 'eventId', KeyType: 'HASH' }],
      GlobalSecondaryIndexes: [
        {
          IndexName: 'incidentId-index',
          KeySchema: [{ AttributeName: 'incidentId', KeyType: 'HASH' }],
          Projection: { ProjectionType: 'ALL' },
        },
      ],
    },
    {
      TableName: config.incidentsTable,
      BillingMode: 'PAY_PER_REQUEST',
      AttributeDefinitions: [
        { AttributeName: 'incidentId', AttributeType: 'S' },
        { AttributeName: 'shedId', AttributeType: 'S' },
        { AttributeName: 'openedAt', AttributeType: 'S' },
        { AttributeName: 'alertPending', AttributeType: 'S' },
        { AttributeName: 'dueBucket', AttributeType: 'S' },
        { AttributeName: 'nextStepDueAt', AttributeType: 'S' },
      ],
      KeySchema: [{ AttributeName: 'incidentId', KeyType: 'HASH' }],
      GlobalSecondaryIndexes: [
        {
          IndexName: 'shedId-openedAt-index',
          KeySchema: [
            { AttributeName: 'shedId', KeyType: 'HASH' },
            { AttributeName: 'openedAt', KeyType: 'RANGE' },
          ],
          Projection: { ProjectionType: 'ALL' },
        },
        {
          IndexName: 'alertPending-index',
          KeySchema: [
            { AttributeName: 'alertPending', KeyType: 'HASH' },
            { AttributeName: 'openedAt', KeyType: 'RANGE' },
          ],
          Projection: { ProjectionType: 'KEYS_ONLY' },
        },
        {
          IndexName: 'stepDue-index',
          KeySchema: [
            { AttributeName: 'dueBucket', KeyType: 'HASH' },
            { AttributeName: 'nextStepDueAt', KeyType: 'RANGE' },
          ],
          Projection: { ProjectionType: 'KEYS_ONLY' },
        },
      ],
    },
    {
      TableName: config.notificationAttemptsTable,
      BillingMode: 'PAY_PER_REQUEST',
      AttributeDefinitions: [
        { AttributeName: 'incidentId', AttributeType: 'S' },
        { AttributeName: 'attemptId', AttributeType: 'S' },
        { AttributeName: 'caretakerId', AttributeType: 'S' },
        { AttributeName: 'createdAt', AttributeType: 'S' },
      ],
      KeySchema: [
        { AttributeName: 'incidentId', KeyType: 'HASH' },
        { AttributeName: 'attemptId', KeyType: 'RANGE' },
      ],
      GlobalSecondaryIndexes: [
        {
          IndexName: 'caretakerId-createdAt-index',
          KeySchema: [
            { AttributeName: 'caretakerId', KeyType: 'HASH' },
            { AttributeName: 'createdAt', KeyType: 'RANGE' },
          ],
          Projection: { ProjectionType: 'ALL' },
        },
      ],
    },
    {
      TableName: config.responseActionsTable,
      BillingMode: 'PAY_PER_REQUEST',
      AttributeDefinitions: [
        { AttributeName: 'incidentId', AttributeType: 'S' },
        { AttributeName: 'clientActionId', AttributeType: 'S' },
      ],
      KeySchema: [
        { AttributeName: 'incidentId', KeyType: 'HASH' },
        { AttributeName: 'clientActionId', KeyType: 'RANGE' },
      ],
    },
    {
      TableName: config.shedChangesTable,
      BillingMode: 'PAY_PER_REQUEST',
      AttributeDefinitions: [
        { AttributeName: 'shedId', AttributeType: 'S' },
        { AttributeName: 'seq', AttributeType: 'N' },
      ],
      KeySchema: [
        { AttributeName: 'shedId', KeyType: 'HASH' },
        { AttributeName: 'seq', KeyType: 'RANGE' },
      ],
    },
  ];
}

export function buildApiGatewayEvent(req: ApiCallRequest, lambdaAuthContext?: Record<string, string>): APIGatewayProxyEventV2 {
  const path = req.path.startsWith('/v1') ? req.path : `/v1${req.path}`;
  return {
    version: '2.0',
    routeKey: `${req.method.toUpperCase()} ${path}`,
    rawPath: path,
    rawQueryString: '',
    headers: {
      'content-type': 'application/json',
      ...(req.headers ?? {}),
    },
    queryStringParameters: req.queryStringParameters,
    body: req.body !== undefined ? (typeof req.body === 'string' ? req.body : JSON.stringify(req.body)) : undefined,
    isBase64Encoded: false,
    requestContext: {
      accountId: '000000000000',
      apiId: 'local-test',
      domainName: 'localhost',
      domainPrefix: 'localhost',
      requestId: newId('req'),
      routeKey: `${req.method.toUpperCase()} ${path}`,
      stage: '$default',
      time: new Date().toISOString(),
      timeEpoch: Date.now(),
      http: {
        method: req.method.toUpperCase(),
        path,
        protocol: 'HTTP/1.1',
        sourceIp: req.sourceIp ?? '127.0.0.1',
        userAgent: 'vitest',
      },
      ...(lambdaAuthContext
        ? {
            authorizer: {
              lambda: lambdaAuthContext,
            },
          }
        : {}),
    } as APIGatewayProxyEventV2['requestContext'],
  };
}

export async function createTestEnv(initialNowMs = Date.parse('2026-12-18T10:00:00.000Z')): Promise<TestEnv> {
  const stage = `t_${Date.now()}_${Math.random().toString(36).slice(2, 8)}`;
  const config = loadConfig({
    ...process.env,
    STAGE: stage,
    DYNAMODB_ENDPOINT: DYNAMO_ENDPOINT,
    AWS_REGION: 'ap-south-1',
    AWS_ACCESS_KEY_ID: 'local',
    AWS_SECRET_ACCESS_KEY: 'local',
    CURSOR_HMAC_SECRET: 'test-cursor-hmac-secret-32-bytes-minimum',
  });

  const { raw, doc } = createDynamoClients(config);
  const defs = tableDefinitions(config);
  for (const def of defs) {
    await raw.send(new CreateTableCommand(def));
  }

  let currentNowMs = initialNowMs;
  const logs: string[] = [];
  const logger = new RedactingLogger('test', (line) => logs.push(line));

  const callAuthorizer = async (authHeader: string | undefined, path = '/v1/devices/refresh') => {
    const authEvent: APIGatewayRequestAuthorizerEventV2 = {
      version: '2.0',
      type: 'REQUEST',
      routeArn: 'arn:aws:execute-api:ap-south-1:000000000000:local/$default/POST' + path,
      identitySource: authHeader ? [authHeader] : [],
      routeKey: 'POST ' + path,
      rawPath: path,
      rawQueryString: '',
      cookies: [],
      headers: authHeader ? { authorization: authHeader } : {},
      requestContext: {
        accountId: '000000000000',
        apiId: 'local-test',
        domainName: 'localhost',
        domainPrefix: 'localhost',
        requestId: newId('auth'),
        routeKey: 'POST ' + path,
        stage: '$default',
        time: new Date(currentNowMs).toISOString(),
        timeEpoch: currentNowMs,
        http: {
          method: 'POST',
          path,
          protocol: 'HTTP/1.1',
          sourceIp: '127.0.0.1',
          userAgent: 'vitest',
        },
      },
    };
    const res = await authorizeEvent(authEvent, { doc, config, logger, nowMs: () => currentNowMs });
    return {
      isAuthorized: res.isAuthorized,
      context: res.context as Record<string, string> | undefined,
    };
  };

  return {
    config,
    raw,
    doc,
    get nowMs() {
      return currentNowMs;
    },
    setNowMs(ms: number) {
      currentNowMs = ms;
    },
    advanceSec(seconds: number) {
      currentNowMs += seconds * 1000;
    },
    logs,
    logger,
    callAuthorizer,
    async callApi(req: ApiCallRequest) {
      let lambdaCtx: Record<string, string> | undefined;
      if (req.useGatewayAuthorizer) {
        const authHeader = req.headers?.authorization ?? req.headers?.Authorization;
        const authRes = await callAuthorizer(authHeader, req.path);
        if (!authRes.isAuthorized) {
          return {
            statusCode: 401,
            body: { error: { code: 'UNAUTHENTICATED', message: 'Authorizer denied request' } },
            raw: { statusCode: 401 },
          };
        }
        lambdaCtx = authRes.context;
      }
      const ev = buildApiGatewayEvent(req, lambdaCtx);
      const res = await routeApiEvent(ev, { doc, config, logger, nowMs: () => currentNowMs });
      const parsed = res.body ? (JSON.parse(res.body) as Record<string, unknown>) : {};
      return {
        statusCode: res.statusCode ?? 500,
        body: parsed,
        raw: res,
      };
    },
    async cleanup() {
      await Promise.all(
        defs.map(async (d) => {
          try {
            await raw.send(new DeleteTableCommand({ TableName: d.TableName! }));
          } catch {
            // ignore cleanup errors if table already dropped
          }
        }),
      );
      doc.destroy();
      raw.destroy();
    },
  };
}
