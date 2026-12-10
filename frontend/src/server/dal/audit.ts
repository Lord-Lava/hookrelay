import 'server-only';

import { isUuid } from '#lib/delivery-filters.ts';
import { keysetSearch } from '#lib/paging.ts';
import { consolePath, withQuery } from '#server/backend/client.ts';
import type { BackendResult } from '#server/backend/client.ts';
import { auditEventListSchema } from '#server/backend/schemas.ts';
import { mapResult } from '#server/dal/organizations.ts';
import type { ConsoleCaller } from '#server/dal/render.ts';

/**
 * The organization's audit log (docs/AUTH_PLAN.md A.3 and section 5.7; docs/FRONTEND_PLAN.md
 * section 6, F.7): keyset pages, newest first, with `limit` always sent and the cursor passed back
 * unchanged with the same project filter. AUDIT_READ (owners and admins); the backend decides.
 */

/** The audit page of docs/FRONTEND_PLAN.md section 6 sends `limit=50`. */
export const AUDIT_PAGE_LIMIT = 50;

export interface AuditActorView {
  readonly type: 'USER' | 'OPERATOR' | 'SYSTEM';
  /** The acting user's stored email; null for the operator, the system and a deleted user. */
  readonly email: string | null;
}

export interface AuditEventView {
  readonly id: string;
  readonly action: string;
  readonly targetType: string;
  readonly targetId: string | null;
  readonly projectId: string | null;
  readonly actor: AuditActorView;
  /** The API's allowlisted pairs, in the order the API sent them. */
  readonly details: readonly (readonly [name: string, value: string])[];
  readonly requestId: string | null;
  readonly createdAt: string;
}

export interface AuditPage {
  readonly events: readonly AuditEventView[];
  readonly nextCursor: string | null;
}

export interface AuditQuery {
  readonly limit: number;
  readonly cursor?: string | undefined;
  /** Only this project's rows; validated as a UUID by the page before it reaches here. */
  readonly projectId?: string | undefined;
}

/** `GET …/audit-events?limit&cursor&projectId`: one keyset page. */
export async function listAuditEvents(call: ConsoleCaller, organizationId: string, query: AuditQuery): Promise<BackendResult<AuditPage>> {
  if (query.projectId !== undefined && !isUuid(query.projectId)) {
    throw new TypeError('listAuditEvents: projectId is not a UUID');
  }
  const filters: Record<string, string> = query.projectId === undefined ? {} : { projectId: query.projectId.toLowerCase() };
  const search = keysetSearch({ limit: query.limit, cursor: query.cursor }, AUDIT_PAGE_LIMIT, filters);
  const result = await call({
    method: 'GET',
    path: withQuery(consolePath`/v1/console/organizations/${organizationId}/audit-events`, search),
    schema: auditEventListSchema,
  });
  return mapResult(result, (list) => ({
    events: list.events.map((event) => ({
      id: event.id,
      action: event.action,
      targetType: event.targetType,
      targetId: event.targetId,
      projectId: event.projectId,
      actor: { type: event.actor.type, email: event.actor.email },
      details: Object.entries(event.details).map(([name, value]) => [name, value] as const),
      requestId: event.requestId,
      createdAt: event.createdAt,
    })),
    nextCursor: list.nextCursor,
  }));
}
