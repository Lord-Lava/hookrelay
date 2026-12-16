// GET /api/v1/health (plan 11.4, MW-D25, SEC-21): two booleans and nothing else. 503 below the
// code's schema minimum or under maintenance mode; on production also when the preview-only capture
// sink exists in the database (MW-D23): only this route reports it, which the post-deploy check (MW.5)
// relies on; the other routes do not refuse service for it.
import type { RequestContext } from '../app.ts';
import { MIN_SCHEMA_VERSION } from '../schema-gate.ts';
import { json } from '../http.ts';
import { q } from '../sql.ts';

async function isSchemaCurrent(rc: RequestContext): Promise<boolean> {
  try {
    const row = await q(rc.env.DB, 'SELECT version FROM schema_version WHERE id = 1').first<{ version: number }>();
    if (row === null || Number(row.version) < MIN_SCHEMA_VERSION) return false;
    if (rc.config.environment !== 'production') return true;
    const sink = await q(rc.env.DB, "SELECT count(*) AS n FROM sqlite_master WHERE type = 'table' AND name = 'captured_mail'").first<{ n: number }>();
    return Number(sink?.n ?? 0) === 0;
  } catch {
    return false;
  }
}

export async function health(rc: RequestContext, _body: Uint8Array): Promise<Response> {
  const schemaCurrent = await isSchemaCurrent(rc);
  const maintenance = rc.config.maintenance;
  const ok = schemaCurrent && !maintenance;
  return json(ok ? 200 : 503, { status: ok ? 'ok' : 'unavailable', schemaCurrent, maintenance }, ok ? {} : { 'Retry-After': '300' });
}
