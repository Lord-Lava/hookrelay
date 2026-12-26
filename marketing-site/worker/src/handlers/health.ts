// GET /api/v1/health (plan 11.4, MW-D25, SEC-21): two booleans and nothing else. 503 when this code
// cannot run against the schema (below its minimum, or contracted past its level: src/schema-gate.ts)
// or under maintenance, which is the MAINTENANCE_MODE secret or a restore reconciliation in progress
// (the restore lock of migration 0002); on production also when the preview-only capture sink exists
// in the database (MW-D23): only this route reports it, which the post-deploy check (MW.5) relies on;
// the other routes do not refuse service for it.
import type { RequestContext } from '../app.ts';
import { schemaState } from '../schema-gate.ts';
import { json } from '../http.ts';
import { q } from '../sql.ts';

async function captureSinkPresent(rc: RequestContext): Promise<boolean> {
  try {
    const sink = await q(rc.env.DB, "SELECT count(*) AS n FROM sqlite_master WHERE type = 'table' AND name = 'captured_mail'").first<{ n: number }>();
    return Number(sink?.n ?? 0) !== 0;
  } catch {
    return true;
  }
}

export async function health(rc: RequestContext, _body: Uint8Array): Promise<Response> {
  const state = await schemaState(rc.env.DB);
  const schemaCurrent = state.current && !(rc.config.environment === 'production' && (await captureSinkPresent(rc)));
  const maintenance = rc.config.maintenance || state.restoreLocked;
  const ok = schemaCurrent && !maintenance;
  return json(ok ? 200 : 503, { status: ok ? 'ok' : 'unavailable', schemaCurrent, maintenance }, ok ? {} : { 'Retry-After': '300' });
}
