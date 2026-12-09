import type { Metadata } from 'next';

import { NotFoundView } from '#components/ProblemView/ProblemView.tsx';
import { PublicShell } from '#components/PublicShell/PublicShell.tsx';

export const metadata: Metadata = { title: 'Page not found' };

/**
 * 404 for unknown routes, malformed IDs and every resource the backend answers 404 for, another
 * organization's included: one page without hints (design D.19 and E.22; FRONTEND_PLAN F.4 I).
 */
export default function NotFound() {
  return (
    <PublicShell>
      <NotFoundView />
    </PublicShell>
  );
}
