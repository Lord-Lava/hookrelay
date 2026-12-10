/**
 * The idle warning's Server Action answer as it travels in a React Server Components (Flight)
 * response: the `IdleDeadline` object (`#lib/idle-session.ts`) serialized as JSON in its own row or
 * inline, with the keys in the order `toIdleDeadline` (`src/server/session/idle.ts`) writes them.
 * Used by the standalone check, which proves the form on the real build, and by the e2e tests,
 * which rewrite the duration the browser sees (they cannot move the built image's clock). Pure, no
 * dependencies, so both runners import it.
 */

const DEADLINE = /\{"session":"(live|ended)"(?:,"remainingMs":(\d+(?:\.\d+)?),"limit":"(idle|absolute)")?\}/;

export type WireDeadline =
  | { readonly session: 'live'; readonly remainingMs: number; readonly limit: 'idle' | 'absolute' }
  | { readonly session: 'ended' };

/** The one idle deadline of a Server Action response body, or null when the body holds none. */
export function findIdleDeadline(body: string): WireDeadline | null {
  const matches = body.match(new RegExp(DEADLINE.source, 'g')) ?? [];
  if (matches.length !== 1) {
    return null;
  }
  const [, session, remaining, limit] = DEADLINE.exec(matches[0] ?? '') ?? [];
  if (session === 'ended') {
    return { session: 'ended' };
  }
  return { session: 'live', remainingMs: Number(remaining), limit: limit === 'absolute' ? 'absolute' : 'idle' };
}

/** `body` with its one idle deadline replaced by `deadline`, in the same serialization. */
export function replaceIdleDeadline(body: string, deadline: WireDeadline): string {
  if (findIdleDeadline(body) === null) {
    throw new Error('the response holds no single idle deadline to replace');
  }
  const text =
    deadline.session === 'ended'
      ? '{"session":"ended"}'
      : `{"session":"live","remainingMs":${String(Math.round(deadline.remainingMs))},"limit":"${deadline.limit}"}`;
  return body.replace(DEADLINE, text);
}
