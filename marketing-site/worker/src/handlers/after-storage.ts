// The answers after the waitlist's data is deleted for good (src/end.ts storageEnds; ADR-042, amendment "the
// end of the waitlist"). The links in the last mails must keep working for weeks, and none of them has an entry
// any more. So each request proves itself with its key, as before, and nothing new is stored, not even a
// counter. The answer follows the facts: an entry that a failed cleanup left behind is really ended by the ordinary
// handler. A database that does not answer counts as deleted only after the promised moment (deletedBy); before it
// nobody knows, and the answer is 503.
import type { RequestContext } from '../app.ts';
import { reached } from '../end.ts';
import { decodeUtf8, HttpError, json, parseStrictJson, problem } from '../http.ts';
import { q } from '../sql.ts';
import { verifyLink } from '../tokens.ts';
import { isOneClickBody, manageToken } from './manage.ts';
import { isSigned } from './provider-events.ts';

async function entryLeft(rc: RequestContext, id: string): Promise<boolean> {
  try {
    return (await q(rc.env.DB, 'SELECT 1 AS found FROM waitlist_entry WHERE id = :id', { id }).first()) !== null;
  } catch (error) {
    if (!reached(rc.config, 'deletedBy', rc.now, rc.request)) throw error;
    return false;
  }
}

/** The withdrawal is done already, unless the entry is still there (null). The one-click route is the one with its token in the path. */
export const withdrawalWithoutStorage = (status: 'already-deleted' | 'erased') => async (rc: RequestContext, body: Uint8Array): Promise<Response | null> => {
  const [oneClickToken] = rc.params;
  if (oneClickToken !== undefined && !(await isOneClickBody(rc.request, body))) return problem(400, 'invalid-request', rc.requestId);
  const link = await (oneClickToken === undefined ? verifyLink(rc.config, 'manage', manageToken(body)) : verifyLink(rc.config, 'unsubscribe', oneClickToken));
  if (link === null) return problem(400, 'invalid-link', rc.requestId);
  return (await entryLeft(rc, link.entryId)) ? null : json(200, { status });
};

/** Every confirmation and follow-up token expired weeks ago. */
export async function linkExpired(rc: RequestContext, body: Uint8Array): Promise<Response> {
  parseStrictJson(decodeUtf8(body));
  return problem(410, 'link-expired', rc.requestId);
}

/** A late bounce or complaint: no mail will follow, so its address is not even stored as a hash. */
export async function acknowledgeEvent(rc: RequestContext, body: Uint8Array): Promise<Response> {
  const key = rc.config.providerEventsKey;
  if (key === null) throw new HttpError(404, 'not-found');
  if (!(await isSigned(key, rc.request.headers, body, rc.now))) throw new HttpError(401, 'invalid-signature');
  return json(200, { status: 'received' });
}
