import 'server-only';

import { offsetSearch, PAGE_SIZES } from '#lib/paging.ts';
import { consolePath, withQuery } from '#server/backend/client.ts';
import type { BackendResult } from '#server/backend/client.ts';
import { BackendError } from '#server/backend/problems.ts';
import { createdEndpointSchema, endpointListSchema, rotatedSecretSchema, webhookEndpointSchema } from '#server/backend/project-resource-schemas.ts';
import { mapResult } from '#server/dal/organizations.ts';
import type { ConsoleCaller } from '#server/dal/render.ts';

/**
 * A project's webhook endpoints through the console (docs/AUTH_PLAN.md A.6; docs/FRONTEND_PLAN.md
 * section 6, F.6): offset pages with the total, one endpoint, creation and rotation (the only
 * answers that hold a signing secret, shown once), changes, enabling, disabling and deletion.
 * Paths come from validated UUIDs and fixed segments only; the DTOs are built field by field
 * (section 5.4). A signing secret is never logged, never part of a URL and never kept by the BFF:
 * it passes from the console's answer to the Server Action's result.
 */

export interface EndpointView {
  readonly id: string;
  readonly url: string;
  /** Shown only in this dashboard; null when there is none. */
  readonly description: string | null;
  readonly enabled: boolean;
  readonly createdAt: string;
  /** Null until the endpoint is first changed. */
  readonly updatedAt: string | null;
}

export interface EndpointPage {
  readonly endpoints: readonly EndpointView[];
  /** The page that applied (0-based) and its size. */
  readonly page: number;
  readonly size: number;
  /** The project's endpoints in all: "Page N of M" and "N endpoints". */
  readonly total: number;
}

export interface CreatedEndpointView {
  readonly endpoint: EndpointView;
  /** `whsec_…`: for the Server Action's result only. */
  readonly signingSecret: string;
}

export interface RotatedSecretView {
  readonly url: string;
  /** `whsec_…`: for the Server Action's result only. */
  readonly signingSecret: string;
}

interface EndpointRecord {
  readonly id: string;
  readonly url: string;
  readonly description?: string | null;
  readonly enabled: boolean;
  readonly createdAt: string;
  readonly updatedAt: string | null;
}

function toView(endpoint: EndpointRecord): EndpointView {
  return {
    id: endpoint.id,
    url: endpoint.url,
    // An empty description (the way a change removes one) is no description.
    description: endpoint.description === '' || endpoint.description === undefined ? null : endpoint.description,
    enabled: endpoint.enabled,
    createdAt: endpoint.createdAt,
    updatedAt: endpoint.updatedAt,
  };
}

/** The answer belongs to the requested project; anything else is a broken contract, never data to show. */
function requireProject<T extends { readonly projectId: string }>(result: BackendResult<T>, projectId: string): BackendResult<T> {
  if (result.ok && result.value.projectId !== projectId.toLowerCase()) {
    throw new BackendError('invalid_response');
  }
  return result;
}

/** `GET …/endpoints?page&size`: `page` and `size` always sent (the endpoints page sends size 20). */
export async function listEndpoints(
  call: ConsoleCaller,
  projectId: string,
  page: { readonly page?: number; readonly size?: number } = {},
): Promise<BackendResult<EndpointPage>> {
  const result = await call({
    method: 'GET',
    path: withQuery(consolePath`/v1/console/projects/${projectId}/endpoints`, offsetSearch(page, PAGE_SIZES.endpoints)),
    schema: endpointListSchema,
  });
  if (result.ok && result.value.endpoints.some((endpoint) => endpoint.projectId !== projectId.toLowerCase())) {
    throw new BackendError('invalid_response');
  }
  return mapResult(result, (list) => ({ endpoints: list.endpoints.map(toView), page: list.page, size: list.size, total: list.total }));
}

/** `GET …/endpoints/{id}`: 404 for an unknown endpoint and for another project's alike. */
export async function getEndpoint(call: ConsoleCaller, projectId: string, endpointId: string): Promise<BackendResult<EndpointView>> {
  const result = await call({
    method: 'GET',
    path: consolePath`/v1/console/projects/${projectId}/endpoints/${endpointId}`,
    schema: webhookEndpointSchema,
  });
  return mapResult(requireProject(result, projectId), toView);
}

/** `POST …/endpoints` (ENDPOINT_WRITE): the URL and an optional description; 201 with the secret once. */
export async function createEndpoint(
  call: ConsoleCaller,
  projectId: string,
  request: { readonly url: string; readonly description: string | null },
): Promise<BackendResult<CreatedEndpointView>> {
  const result = await call({
    method: 'POST',
    path: consolePath`/v1/console/projects/${projectId}/endpoints`,
    body: { url: request.url, description: request.description },
    schema: createdEndpointSchema,
  });
  return mapResult(requireProject(result, projectId), (created) => ({
    endpoint: toView(created),
    signingSecret: created.signingSecret,
  }));
}

/**
 * `PATCH …/endpoints/{id}` (ENDPOINT_WRITE): a new URL and description. A new URL retargets the
 * endpoint's queued deliveries (ADR-019); an empty description is sent as the empty string.
 */
export async function updateEndpoint(
  call: ConsoleCaller,
  projectId: string,
  endpointId: string,
  request: { readonly url: string; readonly description: string },
): Promise<BackendResult<EndpointView>> {
  const result = await call({
    method: 'PATCH',
    path: consolePath`/v1/console/projects/${projectId}/endpoints/${endpointId}`,
    body: { url: request.url, description: request.description },
    schema: webhookEndpointSchema,
  });
  return mapResult(requireProject(result, projectId), toView);
}

/** `POST …/endpoints/{id}/enable` or `/disable` (ENDPOINT_WRITE): idempotent; 200 without a body the page reads. */
export async function setEndpointEnabled(call: ConsoleCaller, projectId: string, endpointId: string, enabled: boolean): Promise<BackendResult<undefined>> {
  return call<undefined>({
    method: 'POST',
    path: enabled
      ? consolePath`/v1/console/projects/${projectId}/endpoints/${endpointId}/enable`
      : consolePath`/v1/console/projects/${projectId}/endpoints/${endpointId}/disable`,
    schema: null,
  });
}

/** `POST …/endpoints/{id}/rotate-secret` (ENDPOINT_WRITE): the old secret stops working at once; the new one once. */
export async function rotateEndpointSecret(call: ConsoleCaller, projectId: string, endpointId: string): Promise<BackendResult<RotatedSecretView>> {
  const result = await call({
    method: 'POST',
    path: consolePath`/v1/console/projects/${projectId}/endpoints/${endpointId}/rotate-secret`,
    schema: rotatedSecretSchema,
  });
  if (result.ok && result.value.id !== endpointId.toLowerCase()) {
    throw new BackendError('invalid_response');
  }
  return mapResult(requireProject(result, projectId), (rotated) => ({ url: rotated.url, signingSecret: rotated.signingSecret }));
}

/** `DELETE …/endpoints/{id}` (ENDPOINT_WRITE): queued deliveries are cancelled; delivery history is kept. */
export async function deleteEndpoint(call: ConsoleCaller, projectId: string, endpointId: string): Promise<BackendResult<undefined>> {
  return call<undefined>({
    method: 'DELETE',
    path: consolePath`/v1/console/projects/${projectId}/endpoints/${endpointId}`,
    schema: null,
  });
}
