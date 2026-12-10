import { LoadingSkeleton } from '#components/LoadingSkeleton/LoadingSkeleton.tsx';

/** The loading state of an endpoint (docs/design/dashboard.md D.18). */
export default function EndpointLoading() {
  return <LoadingSkeleton />;
}
