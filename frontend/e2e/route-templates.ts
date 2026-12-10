/**
 * The page routes the every-route checks visit (e2e/routes.ts), as the templates of their
 * page files under `src/app/`, and the pages they leave to other tests. Dependency-free, so the unit
 * test test/route-coverage.test.ts can compare it with the app tree and fail when a page (F.8's
 * billing pages, say) is in neither list (F.9 PR review 7).
 */

/** Each visited route: its label in the scans' summaries and its page template. */
export const EVERY_ROUTE_TEMPLATES = [
  { label: 'organizations', template: '/organizations' },
  { label: 'onboarding', template: '/onboarding' },
  { label: 'organization overview', template: '/organizations/[organizationId]' },
  { label: 'organization settings', template: '/organizations/[organizationId]/settings' },
  { label: 'members', template: '/organizations/[organizationId]/members' },
  { label: 'invitations', template: '/organizations/[organizationId]/invitations' },
  { label: 'audit log', template: '/organizations/[organizationId]/audit' },
  { label: 'new project', template: '/organizations/[organizationId]/projects/new' },
  { label: 'project overview', template: '/projects/[projectId]' },
  { label: 'project settings', template: '/projects/[projectId]/settings' },
  { label: 'API keys', template: '/projects/[projectId]/api-keys' },
  { label: 'endpoints', template: '/projects/[projectId]/endpoints' },
  { label: 'endpoint', template: '/projects/[projectId]/endpoints/[endpointId]' },
  { label: 'deliveries', template: '/projects/[projectId]/deliveries' },
  { label: 'delivery', template: '/projects/[projectId]/deliveries/[deliveryId]' },
  { label: 'event', template: '/projects/[projectId]/events/[eventId]' },
  { label: 'account', template: '/account' },
  // An organization ID that names no organization: the not-found page.
  { label: 'not found', template: '/organizations/[unknownOrganizationId]' },
  { label: 'invitation accept, incomplete link', template: '/invitations/accept' },
] as const;

/** Pages not in the every-route list, each with the test that visits it. */
export const ROUTES_VISITED_ELSEWHERE: Readonly<Record<string, string>> = {
  '/': 'a redirect without a page of its own (headers-all-routes.spec.ts, "root")',
  '/verify-email': 'shown to an unverified user only (a11y.spec.ts, givenUnverifiedEmail_…)',
  '/signed-out': 'shown after sign-out only (a11y.spec.ts, givenEveryRoute_…; headers-all-routes.spec.ts)',
};

export type EveryRouteLabel = (typeof EVERY_ROUTE_TEMPLATES)[number]['label'];
