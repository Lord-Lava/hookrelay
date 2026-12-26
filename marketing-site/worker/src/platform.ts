// The few Cloudflare Workers platform interfaces the waitlist Worker uses, written out so that the
// Worker has no npm dependency at all, not even a types package (plan SEC-12). They are the subset of
// D1, the rate-limit binding, the static-assets binding and the execution context that the code
// calls; the node:sqlite adapter of the tests (worker/test/d1-sqlite.ts) implements the same subset.

export interface D1Meta {
  changes: number;
  last_row_id?: number;
}

export interface D1Result<T = Record<string, unknown>> {
  results: T[];
  success: boolean;
  meta: D1Meta;
}

export interface D1PreparedStatement {
  bind(...values: unknown[]): D1PreparedStatement;
  first<T = Record<string, unknown>>(): Promise<T | null>;
  all<T = Record<string, unknown>>(): Promise<D1Result<T>>;
  run(): Promise<D1Result>;
}

export interface D1Database {
  prepare(query: string): D1PreparedStatement;
  /** Runs the statements in order as one transaction: all of them take effect, or none. */
  batch(statements: D1PreparedStatement[]): Promise<D1Result[]>;
}

/** The rate-limit binding: approximate, per Cloudflare location. */
export interface RateLimit {
  limit(options: { key: string }): Promise<{ success: boolean }>;
}

export interface Fetcher {
  fetch(request: Request): Promise<Response>;
}

export interface ExecutionContext {
  waitUntil(promise: Promise<unknown>): void;
}

export interface ScheduledController {
  cron: string;
  scheduledTime: number;
}
