import { LoadingSkeleton } from '#components/LoadingSkeleton/LoadingSkeleton.tsx';

/** The loading state of an organization's members (docs/design/dashboard.md D.18). */
export default function MembersLoading() {
  return <LoadingSkeleton title="Members" />;
}
