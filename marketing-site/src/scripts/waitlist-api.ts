// Shared by the waitlist's browser scripts: same-origin JSON posts without credentials, the problem
// code of an answer, and the token of a link fragment, which is removed from the address bar as soon
// as it is read (plan SEC-10, MW-D06), so it never stays in history, a bookmark or a shared URL.

export interface Answer {
  status: number;
  code: string | null;
  retryAfter: number;
  body: Record<string, unknown>;
}

/** Posts JSON to a same-origin route; a network failure resolves with status 0. */
export async function postJson(url: string, body: unknown, headers: Record<string, string> = {}): Promise<Answer> {
  let response: Response;
  try {
    response = await fetch(url, {
      method: 'POST',
      credentials: 'omit',
      cache: 'no-store',
      redirect: 'error',
      headers: { 'Content-Type': 'application/json', ...headers },
      body: JSON.stringify(body),
    });
  } catch {
    return { status: 0, code: null, retryAfter: 0, body: {} };
  }
  let parsed: Record<string, unknown> = {};
  if (response.status !== 204) {
    try {
      parsed = (await response.json()) as Record<string, unknown>;
    } catch {
      parsed = {};
    }
  }
  return {
    status: response.status,
    code: typeof parsed.code === 'string' ? parsed.code : null,
    retryAfter: Number(response.headers.get('retry-after') ?? 0) || 0,
    body: parsed,
  };
}

/** The token of a "#token=…" fragment, removed from the address bar before anything else happens. */
export function takeFragmentToken(): string | null {
  const match = /^#token=([A-Za-z0-9._-]{1,200})$/.exec(window.location.hash);
  if (window.location.hash !== '') history.replaceState(null, '', `${window.location.pathname}${window.location.search}`);
  return match === null ? null : match[1]!;
}

/** Shows exactly one of the elements marked data-state inside `root`, and moves focus to it. */
export function showState(root: HTMLElement, name: string, focus = true): void {
  for (const element of root.querySelectorAll<HTMLElement>('[data-state]')) element.hidden = element.dataset.state !== name;
  const shown = root.querySelector<HTMLElement>(`[data-state="${name}"]`);
  if (shown !== null && focus) shown.focus();
}

/** The state of an unsuccessful answer: rate limit, maintenance (Retry-After 300), outage or network. */
export function failureState(answer: Answer): 'rateLimited' | 'maintenance' | 'unavailable' | 'network' {
  if (answer.status === 0) return 'network';
  if (answer.status === 429) return 'rateLimited';
  if (answer.status === 503 && answer.retryAfter >= 300) return 'maintenance';
  return 'unavailable';
}
