import { LoadingSkeleton } from '#components/LoadingSkeleton/LoadingSkeleton.tsx';

/** The loading state of an organization's invitations (docs/design/dashboard.md D.18). */
export default function InvitationsLoading() {
  return <LoadingSkeleton title="Invitations" />;
}
