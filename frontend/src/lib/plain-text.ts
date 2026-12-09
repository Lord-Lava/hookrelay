/**
 * A plain-text response that no cache may store: the health answer of `/healthz` and, from step F.2,
 * the proxy's "Forbidden" refusals (docs/FRONTEND_PLAN.md sections 5.3 and 7).
 */
export function plainTextResponse(body: string, status: number): Response {
  return new Response(body, {
    status,
    headers: {
      'Cache-Control': 'no-store',
      'Content-Type': 'text/plain; charset=utf-8',
    },
  });
}
