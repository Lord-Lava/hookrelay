'use client';

import Link from '#components/Link/Link.tsx';

import { button } from '#components/Button/Button.tsx';

/**
 * An error no page handled (design D.19): a fixed sentence, never the exception text. Next.js
 * hides server error messages in production and passes only an opaque digest, which the server log
 * of the same request carries; pages show the request ID themselves for console failures.
 */
export default function ErrorPage({ error, reset }: { readonly error: Error & { digest?: string }; readonly reset: () => void }) {
  return (
    <main id="main" tabIndex={-1}>
      <h1>Something went wrong</h1>
      <p>Try again. If it keeps happening, contact support{error.digest === undefined ? '.' : ` with this reference: ${error.digest}.`}</p>
      <p>
        <button type="button" className={button.primary} onClick={reset}>
          Try again
        </button>{' '}
        <Link href="/organizations">Go to your organizations</Link>
      </p>
    </main>
  );
}
