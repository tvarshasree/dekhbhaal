import { InvokeCommand, LambdaClient } from '@aws-sdk/client-lambda';
import { ConflictException, CreateScheduleCommand, SchedulerClient } from '@aws-sdk/client-scheduler';
import { sha256Hex } from './crypto';

export type AlertTickPayload =
  | { kind: 'step'; incidentId: string; stepIndex: number }
  | { kind: 'test'; testId: string }
  | { kind: 'update'; incidentId: string };

export interface StepScheduler {
  schedule(incidentId: string, stepIndex: number, atMs: number): Promise<void>;
}

export interface AlertInvoker {
  invoke(payload: AlertTickPayload): Promise<void>;
}

export class EventBridgeStepScheduler implements StepScheduler {
  private readonly client = new SchedulerClient({});

  constructor(private readonly env: NodeJS.ProcessEnv = process.env) {}

  async schedule(incidentId: string, stepIndex: number, atMs: number): Promise<void> {
    try {
      await this.client.send(
        new CreateScheduleCommand({
          // Hashed: incident ids come from the phone and schedule names are restricted.
          Name: `${sha256Hex(incidentId).slice(0, 40)}-s${stepIndex}`,
          GroupName: this.env.SCHEDULE_GROUP,
          ScheduleExpression: `at(${new Date(atMs).toISOString().slice(0, 19)})`,
          FlexibleTimeWindow: { Mode: 'OFF' },
          ActionAfterCompletion: 'DELETE',
          Target: {
            Arn: this.env.ALERT_TICK_ARN,
            RoleArn: this.env.SCHEDULER_ROLE_ARN,
            Input: JSON.stringify({ kind: 'step', incidentId, stepIndex } satisfies AlertTickPayload),
            DeadLetterConfig: { Arn: this.env.ALERT_TICK_DLQ_ARN },
          },
        }),
      );
    } catch (err) {
      if (!(err instanceof ConflictException)) throw err;
    }
  }
}

export class LambdaAlertInvoker implements AlertInvoker {
  private readonly client = new LambdaClient({});

  constructor(private readonly functionName = process.env.ALERT_TICK_FUNCTION) {}

  async invoke(payload: AlertTickPayload): Promise<void> {
    await this.client.send(
      new InvokeCommand({
        FunctionName: this.functionName,
        InvocationType: 'Event',
        Payload: Buffer.from(JSON.stringify(payload)),
      }),
    );
  }
}
