import { LoadingSkeleton } from '#components/LoadingSkeleton/LoadingSkeleton.tsx';

/**
 * The loading state of an organization's pages (docs/design/dashboard.md D.18): shown inside the
 * shell, whose sidebar stays, while the page's console calls run.
 */
export default function OrganizationLoading() {
  return <LoadingSkeleton />;
}
