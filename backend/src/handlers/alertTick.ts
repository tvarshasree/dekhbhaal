import { EventBridgeStepScheduler, type AlertTickPayload } from '../lib/alertClients';
import { loadConfig } from '../lib/config';
import { createDynamoClients } from '../lib/dynamo';
import { FcmSender, ssmServiceAccountLoader } from '../lib/push';
import { runStep, sendIncidentUpdate, sendTestAlerts, type AlertDeps } from '../lib/runStep';

let cached: AlertDeps | undefined;

/** Shared by alertTick and notifier, the only functions that may read the FCM key. */
export function defaultAlertDeps(): AlertDeps {
  if (!cached) {
    const config = loadConfig();
    cached = {
      doc: createDynamoClients(config).doc,
      config,
      sender: new FcmSender(ssmServiceAccountLoader(process.env.FCM_PARAMETER_NAME ?? '')),
      scheduler: new EventBridgeStepScheduler(),
    };
  }
  return cached;
}

export async function handleAlertTick(payload: AlertTickPayload, deps: AlertDeps): Promise<void> {
  if (payload.kind === 'test') {
    await sendTestAlerts(payload.testId, deps);
  } else if (payload.kind === 'update') {
    await sendIncidentUpdate(payload.incidentId, deps);
  } else {
    await runStep(payload.incidentId, payload.stepIndex, deps);
  }
}

export const handler = async (payload: AlertTickPayload) => handleAlertTick(payload, defaultAlertDeps());
