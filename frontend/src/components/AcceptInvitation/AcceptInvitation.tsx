'use client';

import Link from '#components/Link/Link.tsx';
import { useActionState, useEffect, useRef, useState } from 'react';
import type { ReactNode } from 'react';

import { Banner } from '#components/Banner/Banner.tsx';
import { button } from '#components/Button/Button.tsx';
import type { AcceptOutcome } from '#lib/form-state.ts';
import { isInvitationToken } from '#lib/invitation-token.ts';
import { tryAgainIn } from '#lib/format.ts';
import { brand } from '#lib/brand.ts';

/** Where sign-in returns to: this page, without the fragment (the token is stashed by then). */
const SIGN_IN = '/auth/login?returnTo=%2Finvitations%2Faccept';
const FRAGMENT_PREFIX = '#token=';

type Phase =
  | { readonly kind: 'reading' | 'sign-in' | 'join' | 'incomplete' | 'expired' }
  | { readonly kind: 'too-many'; readonly retryAfterSeconds: number }
  | { readonly kind: 'stash-failed' };

export interface AcceptInvitationProps {
  readonly signedIn: boolean;
  readonly email: string | null;
  /** The browser's `__Host-hr_invite` cookie names a live stash entry. */
  readonly stashed: boolean;
  /** The cookie is present (it may name an entry that expired or was used). */
  readonly stashCookie: boolean;
  readonly accept: () => Promise<AcceptOutcome>;
}

/**
 * Reads the token from the URL fragment once, removes it from the address bar at once with
 * `history.replaceState`, and posts it to `/invitations/stash` (same origin, POST, JSON body):
 * the token never enters browser storage, a query string or a GET request (FRONTEND_PLAN F.4 H.3
 * and I). Returns null when the fragment holds no token.
 */
function takeFragmentToken(): string | null | 'malformed' {
  const { hash, pathname, search } = window.location;
  if (!hash.startsWith(FRAGMENT_PREFIX)) {
    return null;
  }
  window.history.replaceState(window.history.state, '', pathname + search);
  const token = hash.slice(FRAGMENT_PREFIX.length);
  return isInvitationToken(token) ? token : 'malformed';
}

async function stash(token: string): Promise<Phase | 'stashed'> {
  try {
    const response = await fetch('/invitations/stash', {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ token }),
      credentials: 'same-origin',
      cache: 'no-store',
    });
    if (response.status === 204) {
      return 'stashed';
    }
    if (response.status === 429) {
      const seconds = Number(response.headers.get('retry-after') ?? '60');
      return { kind: 'too-many', retryAfterSeconds: Number.isInteger(seconds) && seconds > 0 ? seconds : 60 };
    }
    return response.status === 400 ? { kind: 'incomplete' } : { kind: 'stash-failed' };
  } catch {
    return { kind: 'stash-failed' };
  }
}

/**
 * The phase after the page has looked at its fragment: none (keep the server's phase, or say why
 * there is nothing to accept), a malformed one, or the stash's answer for a well-formed token.
 */
async function nextPhase(token: string | null | 'malformed', current: Phase, stashCookie: boolean): Promise<Phase | 'stashed' | null> {
  if (token === null) {
    return current.kind === 'reading' ? { kind: stashCookie ? 'expired' : 'incomplete' } : null;
  }
  return token === 'malformed' ? { kind: 'incomplete' } : stash(token);
}

function initialPhase({ signedIn, stashed }: AcceptInvitationProps): Phase {
  if (stashed) {
    return { kind: signedIn ? 'join' : 'sign-in' };
  }
  return { kind: 'reading' };
}

/** The invitation accept page of docs/design/dashboard.md E.8 (every state of plan F.4 H.3). */
export function AcceptInvitation(props: AcceptInvitationProps) {
  const { signedIn, email, stashCookie, accept } = props;
  const [phase, setPhase] = useState<Phase>(() => initialPhase(props));
  const [outcome, acceptAction, accepting] = useActionState(accept, { kind: 'idle' } as AcceptOutcome);

  useEffect(() => {
    let active = true;
    // The fragment is read and removed from the address bar at once; the page's state follows
    // from it (and from the stash's answer) in a callback.
    const token = takeFragmentToken();
    void nextPhase(token, phase, stashCookie).then((next) => {
      if (!active || next === null) {
        return;
      }
      if (next !== 'stashed') {
        setPhase(next);
        return;
      }
      setPhase({ kind: signedIn ? 'join' : 'sign-in' });
      if (!signedIn) {
        window.location.assign(new URL(SIGN_IN, window.location.origin).href);
      }
    });
    return () => {
      active = false;
    };
    // Runs once per page load: the fragment is read and removed on the first run.
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, []);

  if (outcome.kind !== 'idle') {
    return <Outcome outcome={outcome} email={email} />;
  }
  switch (phase.kind) {
    case 'reading':
      return (
        <Step title="Opening your invitation">
          <p role="status">Opening your invitation…</p>
          <noscript>
            <p>Turn on JavaScript to accept this invitation.</p>
          </noscript>
        </Step>
      );
    case 'sign-in':
      return (
        <Step title="Sign in to accept your invitation">
          <p>Sign in or create an account with the email address the invitation was sent to.</p>
          <p>
            <a href={SIGN_IN} className={button.primary}>
              Sign in
            </a>
          </p>
        </Step>
      );
    case 'join':
      return (
        <Step title="Join this organization?">
          <p>You have an invitation to join an organization on {brand.productName}.</p>
          {email === null ? null : <p>You are signed in as {email}.</p>}
          <form action={acceptAction}>
            <p>
              <button type="submit" className={button.primary} disabled={accepting}>
                {accepting ? 'Accepting…' : 'Accept invitation'}
              </button>{' '}
              <Link href="/organizations">Not now</Link>
            </p>
          </form>
        </Step>
      );
    case 'incomplete':
      return (
        <Step title="This invitation link is incomplete" tone="danger">
          <p>Open the full link you received.</p>
        </Step>
      );
    case 'expired':
      return <Step title="This invitation link has expired in this browser; open it again" tone="danger" />;
    case 'too-many':
      return (
        <Step title="Too many attempts" tone="danger">
          <p>{tryAgainIn(phase.retryAfterSeconds)}</p>
        </Step>
      );
    case 'stash-failed':
      return (
        <Step title="Something went wrong" tone="danger">
          <p>Open the invitation link again. If it keeps happening, ask the person who invited you for a new link.</p>
        </Step>
      );
  }
}

/**
 * A state of the page. `outcome` marks the answer to the user's Accept (section D.15): the Accept
 * button is gone, so the title takes focus (focus is never lost to the document), and a failure's
 * banner is an alert.
 */
function Step({
  title,
  tone,
  outcome = false,
  children,
}: {
  readonly title: string;
  readonly tone?: 'danger';
  readonly outcome?: boolean;
  readonly children?: ReactNode;
}) {
  const heading = useRef<HTMLHeadingElement>(null);
  useEffect(() => {
    if (outcome) {
      heading.current?.focus();
    }
  }, [outcome]);
  return (
    <>
      <h1 ref={heading} tabIndex={outcome ? -1 : undefined}>
        {title}
      </h1>
      {tone === undefined ? (
        children
      ) : children === undefined ? null : (
        <Banner tone={tone} {...(outcome ? { role: 'alert' as const } : {})}>
          {children}
        </Banner>
      )}
    </>
  );
}

function Outcome({ outcome, email }: { readonly outcome: AcceptOutcome; readonly email: string | null }) {
  switch (outcome.kind) {
    case 'invalid':
      return (
        <Step outcome title="This invitation is not valid" tone="danger">
          <p>It may have expired, been revoked or been used already. Ask the person who invited you for a new link.</p>
          <p>
            <Link href="/organizations">Go to your organizations</Link>
          </p>
        </Step>
      );
    case 'email-mismatch':
      return (
        <Step outcome title="This invitation is for a different email address" tone="danger">
          <p>
            {email === null ? 'You are signed in with another address.' : `You are signed in as ${email}.`} Sign out and sign in with
            the invited address, or ask for a new invitation.
          </p>
          <form method="post" action="/auth/logout">
            <button type="submit" className={button.secondary}>
              Sign out
            </button>
          </form>
        </Step>
      );
    case 'already-member':
      return (
        <Step outcome title="You are already a member" tone="danger">
          <p>
            You are already a member of this organization. <Link href="/organizations">Go to your organizations</Link>
          </p>
        </Step>
      );
    case 'email-not-verified':
      return (
        <Step outcome title="Verify your email address first" tone="danger">
          <p>
            <Link href="/verify-email">Verify your email</Link>
          </p>
        </Step>
      );
    case 'limit':
      return (
        <Step outcome title="You cannot join more organizations" tone="danger">
          <p>Leave an organization you no longer need, then open the link again.</p>
        </Step>
      );
    case 'no-token':
      return <Step outcome title="This invitation link has expired in this browser; open it again" tone="danger" />;
    case 'signed-out':
      return (
        <Step outcome title="Sign in to accept your invitation">
          <p>Your session has ended. Open the invitation link again, then sign in.</p>
        </Step>
      );
    case 'rate-limited':
      return (
        <Step outcome title="Too many attempts" tone="danger">
          <p>{tryAgainIn(outcome.retryAfterSeconds)}</p>
        </Step>
      );
    case 'error':
      return (
        <Step outcome title="Something went wrong" tone="danger">
          <p>Try again. If it keeps happening, contact support with this request ID: {outcome.requestId}.</p>
        </Step>
      );
    case 'idle':
      return null;
  }
}
