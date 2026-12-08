import { cookies } from 'next/headers';
import { redirect } from 'next/navigation';

import { SESSION_COOKIE } from '#server/session/cookies.ts';

/** `/` (docs/FRONTEND_PLAN.md section 6): the organizations with a session cookie, else sign-in. */
export default async function HomePage(): Promise<never> {
  const signedIn = (await cookies()).has(SESSION_COOKIE);
  redirect(signedIn ? '/organizations' : '/auth/login');
}
