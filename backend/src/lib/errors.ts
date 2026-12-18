import type { APIGatewayProxyStructuredResultV2 } from 'aws-lambda';

export type ApiErrorCode =
  | 'VALIDATION_FAILED'
  | 'UNAUTHENTICATED'
  | 'TOKEN_EXPIRED'
  | 'TOKEN_ROTATED'
  | 'TOKEN_REVOKED'
  | 'REFRESH_TOKEN_INVALID'
  | 'REFRESH_TOKEN_EXPIRED'
  | 'FORBIDDEN_ROLE'
  | 'NOT_A_MEMBER'
  | 'NOT_FOUND'
  | 'PAIRING_CODE_USED'
  | 'SETUP_ALREADY_COMPLETED'
  | 'INCIDENT_RESOLVED'
  | 'CONFLICT'
  | 'PAIRING_CODE_EXPIRED'
  | 'SETUP_RECOVERY_EXPIRED'
  | 'CURSOR_EXPIRED'
  | 'PAYLOAD_TOO_LARGE'
  | 'RATE_LIMITED'
  | 'INTERNAL'
  | 'DEPENDENCY_UNAVAILABLE';

export class ApiError extends Error {
  constructor(
    public readonly statusCode: number,
    public readonly code: ApiErrorCode,
    message: string,
    public readonly retryable: boolean = false,
    public readonly details?: Record<string, unknown>,
    public readonly retryAfterSeconds?: number,
  ) {
    super(message);
    this.name = 'ApiError';
  }
}

export function jsonResponse(
  statusCode: number,
  body: unknown,
  requestId: string,
  extraHeaders: Record<string, string> = {},
): APIGatewayProxyStructuredResultV2 {
  return {
    statusCode,
    headers: {
      'content-type': 'application/json',
      'x-request-id': requestId,
      ...extraHeaders,
    },
    body: JSON.stringify(body),
  };
}

export function errorResponse(err: ApiError, requestId: string): APIGatewayProxyStructuredResultV2 {
  const headers: Record<string, string> = {};
  if ((err.statusCode === 429 || err.statusCode === 503) && err.retryAfterSeconds !== undefined) {
    headers['retry-after'] = String(err.retryAfterSeconds);
  }
  return jsonResponse(
    err.statusCode,
    {
      error: {
        code: err.code,
        message: err.message,
        retryable: err.retryable,
        requestId,
        ...(err.details ? { details: err.details } : {}),
      },
    },
    requestId,
    headers,
  );
}
