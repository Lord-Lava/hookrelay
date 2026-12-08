import type { Metadata } from 'next';

export const metadata: Metadata = {
  title: 'Signed in · HookRelay',
};

/**
 * A protected, non-mutating placeholder (docs/FRONTEND_PLAN.md F.3 H.7, created in F.2 for the
 * standalone-server check `test/standalone/`): the proxy's allowlist and the `(dashboard)` layout's
 * `getCurrentUser()` protect it, so it proves the session path of the built server. Step F.4
 * replaces it with the organization pages and deletes it.
 */
export default function AuthCheckPage() {
  return (
    <section>
      <h1>You are signed in</h1>
      <p>The dashboard pages follow in a later release.</p>
    </section>
  );
}
