import { LoadingSkeleton } from '#components/LoadingSkeleton/LoadingSkeleton.tsx';

/** The loading state of a project's settings (docs/design/dashboard.md D.18). */
export default function ProjectSettingsLoading() {
  return <LoadingSkeleton title="Project settings" />;
}
