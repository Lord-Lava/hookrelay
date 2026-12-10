import { LoadingSkeleton } from '#components/LoadingSkeleton/LoadingSkeleton.tsx';

/** The loading state of an organization's settings (docs/design/dashboard.md D.18). */
export default function OrganizationSettingsLoading() {
  return <LoadingSkeleton title="Organization settings" />;
}
