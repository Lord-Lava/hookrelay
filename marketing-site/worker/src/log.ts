// One structured log line per request or cron run (plan 11.10): the route's name, the outcome, the
// problem code, the duration and the request id; counts for cron runs. Never an address, a token, an
// IP address, a user agent, a challenge token, an answer or a URL: the fields are fixed and the
// values are the Worker's own constants and numbers, never request data.

export interface LogFields {
  route: string;
  outcome: string;
  code?: string;
  durationMs: number;
  requestId?: string;
  counts?: Readonly<Record<string, number>>;
}

export type Logger = (line: string) => void;

export function logLine(logger: Logger, fields: LogFields): void {
  logger(JSON.stringify({
    route: fields.route,
    outcome: fields.outcome,
    ...(fields.code === undefined ? {} : { code: fields.code }),
    durationMs: Math.max(0, Math.round(fields.durationMs)),
    ...(fields.requestId === undefined ? {} : { requestId: fields.requestId }),
    ...(fields.counts === undefined ? {} : { counts: fields.counts }),
  }));
}
