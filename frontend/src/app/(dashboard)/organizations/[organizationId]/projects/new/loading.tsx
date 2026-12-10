import { LoadingSkeleton } from '#components/LoadingSkeleton/LoadingSkeleton.tsx';

/** The loading state of the new project form (docs/design/dashboard.md D.18). */
export default function NewProjectLoading() {
  return <LoadingSkeleton title="Create a project" />;
}
