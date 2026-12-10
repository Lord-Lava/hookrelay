import { LoadingSkeleton } from '#components/LoadingSkeleton/LoadingSkeleton.tsx';

/** The loading state of the account page (docs/design/dashboard.md D.18). */
export default function AccountLoading() {
  return <LoadingSkeleton title="Account" />;
}
