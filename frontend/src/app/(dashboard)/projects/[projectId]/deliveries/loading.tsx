import { LoadingSkeleton } from '#components/LoadingSkeleton/LoadingSkeleton.tsx';

/** The loading state of a project's deliveries (docs/design/dashboard.md D.18). */
export default function DeliveriesLoading() {
  return <LoadingSkeleton title="Deliveries" />;
}
