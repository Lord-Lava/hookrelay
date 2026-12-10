'use client';

import Link from '#components/Link/Link.tsx';
import { useSyncExternalStore } from 'react';

import { button } from '#components/Button/Button.tsx';

import styles from './error.module.css';

function subscribe(): () => void {
  return () => undefined;
}

/** The document's request ID, which the root layout puts on `<body>`; none before hydration. */
function documentRequestId(): string {
  return document.body.dataset['requestId'] ?? '';
}

function noRequestId(): string {
  return '';
}

/**
 * An error no page handled (design D.19): a fixed sentence, never the exception text, then the
 * request ID. Next.js hides server error messages in production and passes only an opaque digest;
 * instrumentation.ts logs every server error with its request ID and that digest, shown here as the
 * reference. The request ID is the document's: after a client-side navigation the failed request
 * has its own, and the reference finds it in the log.
 */
export default function ErrorPage({ error, reset }: { readonly error: Error & { digest?: string }; readonly reset: () => void }) {
  const requestId = useSyncExternalStore(subscribe, documentRequestId, noRequestId);
  return (
    <main id="main" tabIndex={-1}>
      <h1>Something went wrong</h1>
      <p>Try again. If it keeps happening, contact support with this request ID.</p>
      {requestId === '' ? null : (
        <p>
          Request ID: <span className={styles['identifier']}>{requestId}</span>
        </p>
      )}
      {error.digest === undefined ? null : (
        <p>
          Reference: <span className={styles['identifier']}>{error.digest}</span>
        </p>
      )}
      <p>
        <button type="button" className={button.primary} onClick={reset}>
          Try again
        </button>{' '}
        <Link href="/organizations">Go to your organizations</Link>
      </p>
    </main>
  );
}
