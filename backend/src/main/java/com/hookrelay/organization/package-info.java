/**
 * Organizations, memberships, invitations and the organization audit log of the console ({@code
 * docs/AUTH_PLAN.md} steps A.3 and A.4; ADR-030, ADR-031): the role and rank rules ({@code
 * domain}), the tenant-scoped SQL ({@code repository}), the services, the membership lookup that
 * authorizes every console request ({@code application}), and the console routes with their
 * permission interceptor and start-up coverage check ({@code api}).
 *
 * <p>It may depend on {@code console}, {@code auth}, {@code project} and {@code common} (Section
 * 5.11); {@code auth}, {@code project}, {@code endpoint}, {@code delivery} and {@code event} never
 * import it and reach it only through the interfaces of {@code com.hookrelay.console}, which this
 * package implements ({@code verifyImportHygiene}).
 */
package com.hookrelay.organization;
