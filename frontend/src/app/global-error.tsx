'use client';

import '../styles/tokens.css';
import '../styles/globals.css';

/**
 * Replaces Next.js's built-in root error page, whose inline `<style>` the nonce CSP would refuse
 * (docs/design/dashboard.md section H.2). Shown only when the root layout itself fails; a fixed
 * sentence and the opaque digest, never the exception text.
 */
export default function GlobalError({ error, reset }: { readonly error: Error & { digest?: string }; readonly reset: () => void }) {
  return (
    <html lang="en">
      <body>
        <main id="main">
          <h1>Something went wrong</h1>
          <p>Try again. If it keeps happening, contact support{error.digest === undefined ? '.' : ` with this reference: ${error.digest}.`}</p>
          <p>
            <button type="button" onClick={reset}>
              Try again
            </button>
          </p>
        </main>
      </body>
    </html>
  );
}
