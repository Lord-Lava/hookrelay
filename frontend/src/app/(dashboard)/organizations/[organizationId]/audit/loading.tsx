import { LoadingSkeleton } from '#components/LoadingSkeleton/LoadingSkeleton.tsx';

/** The loading state of an organization's audit log (docs/design/dashboard.md D.18). */
export default function AuditLogLoading() {
  return <LoadingSkeleton title="Audit log" />;
}
