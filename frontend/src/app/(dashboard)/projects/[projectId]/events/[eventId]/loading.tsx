import { LoadingSkeleton } from '#components/LoadingSkeleton/LoadingSkeleton.tsx';

/** The loading state of an event (docs/design/dashboard.md D.18). */
export default function EventLoading() {
  return <LoadingSkeleton />;
}
