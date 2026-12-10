import { LoadingSkeleton } from '#components/LoadingSkeleton/LoadingSkeleton.tsx';

/** The loading state of a project's API keys (docs/design/dashboard.md D.18). */
export default function ApiKeysLoading() {
  return <LoadingSkeleton title="API keys" />;
}
