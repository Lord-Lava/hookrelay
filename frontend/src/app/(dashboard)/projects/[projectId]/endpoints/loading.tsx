import { LoadingSkeleton } from '#components/LoadingSkeleton/LoadingSkeleton.tsx';

/** The loading state of a project's endpoints (docs/design/dashboard.md D.18). */
export default function EndpointsLoading() {
  return <LoadingSkeleton title="Endpoints" />;
}
