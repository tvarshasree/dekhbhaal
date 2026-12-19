import type { DynamoDBDocumentClient } from '@aws-sdk/lib-dynamodb';
import type { APIGatewayProxyEventV2, APIGatewayProxyStructuredResultV2 } from 'aws-lambda';
import { LambdaAlertInvoker, type AlertInvoker } from '../lib/alertClients';
import { newId } from '../lib/crypto';
import type { AuthContext, DeviceRole, TokenScope, UserRole } from '../lib/authz';
import { loadConfig, type BackendConfig } from '../lib/config';
import { createDynamoClients } from '../lib/dynamo';
import { ApiError, errorResponse, type ApiErrorCode } from '../lib/errors';
import { defaultLogger, type RedactingLogger } from '../lib/logger';
import { JoinRateLimiter } from '../lib/rateLimit';
import { headerOf } from '../lib/validation';
import { handleCaretakerPreferences, handleRegisterToken } from '../routes/caretakers';
import { handleRefreshDevice } from '../routes/devices';
import { handleEventsBatch } from '../routes/events';
import { handleGetShedStatus, handlePostHeartbeat } from '../routes/heartbeat';
import { handleGetIncident, handleListIncidents, handleSyncChanges } from '../routes/incidents';
import { handleCaretakerJoin, handleCreatePairingCode } from '../routes/pairing';
import { handleSetupShed } from '../routes/setup';
import { handleTestAlert } from '../routes/testAlert';
import { handleAcknowledge } from '../routes/acknowledge';
import { authenticateBearer } from './authorizer';

export interface ApiDeps {
  doc: DynamoDBDocumentClient;
  config: BackendConfig;
  logger?: RedactingLogger;
  nowMs?: () => number;
  alerts?: AlertInvoker;
}

function normalizePath(rawPath: string): string {
  const withoutStage = rawPath.startsWith('/v1/') ? rawPath.slice(3) : rawPath === '/v1' ? '/' : rawPath;
  return withoutStage.length > 1 && withoutStage.endsWith('/') ? withoutStage.slice(0, -1) : withoutStage;
}

function authFromEventOrToken(event: APIGatewayProxyEventV2, deps: ApiDeps): Promise<AuthContext> {
  const lambdaCtx = (
    event.requestContext as unknown as {
      authorizer?: { lambda?: Record<string, string> };
    }
  )?.authorizer?.lambda;

  if (lambdaCtx?.authError) {
    return Promise.reject(new ApiError(401, lambdaCtx.authError as ApiErrorCode, 'Authentication failed.'));
  }

  if (lambdaCtx && lambdaCtx.deviceId && lambdaCtx.userId && lambdaCtx.shedId && lambdaCtx.tokenScope) {
    return Promise.resolve({
      deviceId: lambdaCtx.deviceId,
      ...(lambdaCtx.ownerCredentialId ? { ownerCredentialId: lambdaCtx.ownerCredentialId } : {}),
      userId: lambdaCtx.userId,
      userRole: lambdaCtx.userRole as UserRole,
      deviceRole: lambdaCtx.deviceRole as DeviceRole,
      tokenScope: lambdaCtx.tokenScope as TokenScope,
      shedId: lambdaCtx.shedId,
      tokenMatchType: (lambdaCtx.tokenMatchType as 'CURRENT' | 'PREVIOUS') || 'CURRENT',
      matchedTokenHash: lambdaCtx.matchedTokenHash || '',
    });
  }
  return authenticateBearer(headerOf(event.headers, 'authorization'), {
    doc: deps.doc,
    config: deps.config,
    logger: deps.logger,
    nowMs: deps.nowMs,
  });
}

export async function routeApiEvent(
  event: APIGatewayProxyEventV2,
  deps: ApiDeps,
): Promise<APIGatewayProxyStructuredResultV2> {
  const requestId = event.requestContext?.requestId || newId('req');
  const logger = deps.logger ?? defaultLogger;
  const method = (event.requestContext?.http?.method || 'GET').toUpperCase();
  const path = normalizePath(event.rawPath || event.requestContext?.http?.path || '/');

  try {
    if (method === 'POST' && path === '/setup/shed') {
      return await handleSetupShed(event, requestId, deps);
    }

    if (method === 'POST' && path === '/caretakers/join') {
      const rateLimiter = new JoinRateLimiter(
        deps.doc,
        deps.config.rateLimitsTable,
        deps.nowMs ? () => Math.floor(deps.nowMs!() / 1000) : undefined,
      );
      return await handleCaretakerJoin(event, requestId, { ...deps, rateLimiter });
    }

    // Authenticated by the refresh credential in the body, so it must work after the access token expires.
    if (method === 'POST' && path === '/devices/refresh') {
      return await handleRefreshDevice(event, requestId, deps);
    }

    const auth = await authFromEventOrToken(event, deps);

    if (method === 'POST' && path === '/devices/register-token') {
      return await handleRegisterToken(event, auth, requestId, deps);
    }

    const preferencesMatch = path.match(/^\/caretakers\/([^/]+)\/preferences$/);
    if (method === 'PATCH' && preferencesMatch) {
      return await handleCaretakerPreferences(event, decodeURIComponent(preferencesMatch[1]), auth, requestId, deps);
    }

    const pairingMatch = path.match(/^\/sheds\/([^/]+)\/pairing-code$/);
    if (method === 'POST' && pairingMatch) {
      const rateLimiter = new JoinRateLimiter(deps.doc, deps.config.rateLimitsTable);
      return await handleCreatePairingCode(event, decodeURIComponent(pairingMatch[1]), auth, requestId, {
        ...deps,
        rateLimiter,
      });
    }

    const testAlertMatch = path.match(/^\/sheds\/([^/]+)\/test-alert$/);
    if (method === 'POST' && testAlertMatch) {
      return await handleTestAlert(event, decodeURIComponent(testAlertMatch[1]), auth, requestId, {
        ...deps,
        alerts: deps.alerts ?? new LambdaAlertInvoker(),
      });
    }

    const eventsMatch = path.match(/^\/sheds\/([^/]+)\/events\/batch$/);
    if (method === 'POST' && eventsMatch) {
      return await handleEventsBatch(event, decodeURIComponent(eventsMatch[1]), auth, requestId, deps);
    }

    const heartbeatMatch = path.match(/^\/sheds\/([^/]+)\/heartbeat$/);
    if (method === 'POST' && heartbeatMatch) {
      return await handlePostHeartbeat(event, decodeURIComponent(heartbeatMatch[1]), auth, requestId, deps);
    }

    const statusMatch = path.match(/^\/sheds\/([^/]+)\/status$/);
    if (method === 'GET' && statusMatch) {
      return await handleGetShedStatus(decodeURIComponent(statusMatch[1]), auth, requestId, deps);
    }

    const listIncidentsMatch = path.match(/^\/sheds\/([^/]+)\/incidents$/);
    if (method === 'GET' && listIncidentsMatch) {
      return await handleListIncidents(event, decodeURIComponent(listIncidentsMatch[1]), auth, requestId, deps);
    }

    const syncMatch = path.match(/^\/sheds\/([^/]+)\/sync$/);
    if (method === 'GET' && syncMatch) {
      return await handleSyncChanges(event, decodeURIComponent(syncMatch[1]), auth, requestId, deps);
    }

    const acknowledgeMatch = path.match(/^\/incidents\/([^/]+)\/acknowledge$/);
    if (method === 'POST' && acknowledgeMatch) {
      return await handleAcknowledge(decodeURIComponent(acknowledgeMatch[1]), auth, requestId, {
        ...deps,
        alerts: deps.alerts ?? new LambdaAlertInvoker(),
      });
    }

    const getIncidentMatch = path.match(/^\/incidents\/([^/]+)$/);
    if (method === 'GET' && getIncidentMatch) {
      return await handleGetIncident(decodeURIComponent(getIncidentMatch[1]), auth, requestId, deps);
    }

    throw new ApiError(404, 'NOT_FOUND', `Route ${method} ${path} not found.`);
  } catch (err) {
    if (err instanceof ApiError) {
      logger.warn('api_error', { requestId, method, path, code: err.code, statusCode: err.statusCode });
      return errorResponse(err, requestId);
    }
    logger.error('api_unhandled_error', {
      requestId,
      method,
      path,
      errorName: (err as Error)?.name,
      errorMessage: (err as Error)?.message,
    });
    return errorResponse(new ApiError(500, 'INTERNAL', 'Internal server error.', true), requestId);
  }
}

let cachedDeps: ApiDeps | undefined;
function getDefaultDeps(): ApiDeps {
  if (!cachedDeps) {
    const config = loadConfig();
    const { doc } = createDynamoClients(config);
    cachedDeps = { doc, config };
  }
  return cachedDeps;
}

export const handler = async (event: APIGatewayProxyEventV2) => routeApiEvent(event, getDefaultDeps());
