export interface BackendConfig {
  stage: string;
  shedsTable: string;
  setupIdempotencyTable: string;
  usersTable: string;
  devicesTable: string;
  ownerSessionsTable: string;
  pairingCodesTable: string;
  rateLimitsTable: string;
  eventsTable: string;
  incidentsTable: string;
  notificationAttemptsTable: string;
  responseActionsTable: string;
  shedChangesTable: string;
  cursorHmacSecret: string;
  dynamoEndpoint?: string;
  region: string;
}

export function loadConfig(env: NodeJS.ProcessEnv = process.env): BackendConfig {
  const stage = env.STAGE || 'dev';
  return {
    stage,
    shedsTable: env.SHEDS_TABLE || `dekhbhaal-${stage}-sheds`,
    setupIdempotencyTable: env.SETUP_IDEMPOTENCY_TABLE || `dekhbhaal-${stage}-setup-idempotency`,
    usersTable: env.USERS_TABLE || `dekhbhaal-${stage}-users`,
    devicesTable: env.DEVICES_TABLE || `dekhbhaal-${stage}-devices`,
    ownerSessionsTable: env.OWNER_SESSIONS_TABLE || `dekhbhaal-${stage}-owner-sessions`,
    pairingCodesTable: env.PAIRING_CODES_TABLE || `dekhbhaal-${stage}-pairing-codes`,
    rateLimitsTable: env.RATE_LIMITS_TABLE || `dekhbhaal-${stage}-rate-limits`,
    eventsTable: env.EVENTS_TABLE || `dekhbhaal-${stage}-events`,
    incidentsTable: env.INCIDENTS_TABLE || `dekhbhaal-${stage}-incidents`,
    notificationAttemptsTable: env.NOTIFICATION_ATTEMPTS_TABLE || `dekhbhaal-${stage}-notification-attempts`,
    responseActionsTable: env.RESPONSE_ACTIONS_TABLE || `dekhbhaal-${stage}-response-actions`,
    shedChangesTable: env.SHED_CHANGES_TABLE || `dekhbhaal-${stage}-shed-changes`,
    cursorHmacSecret: env.CURSOR_HMAC_SECRET || 'local-dev-only-cursor-signing-secret-32b',
    dynamoEndpoint: env.DYNAMODB_ENDPOINT || undefined,
    region: env.AWS_REGION || 'ap-south-1',
  };
}
