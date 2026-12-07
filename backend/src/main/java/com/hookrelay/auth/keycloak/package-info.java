/**
 * HookRelay's client of the Keycloak Admin REST API ({@code docs/AUTH_PLAN.md} step A.7, H.2;
 * ADR-032): the service account {@code hookrelay-backend-admin} of realm {@code hookrelay}, which
 * holds only {@code manage-users} and {@code view-users}. Account deletion reads a user's live
 * address and deletes the user through it, always outside a database transaction; when the client
 * is configured it also settles a same-second claim conflict of provisioning ({@link
 * com.hookrelay.auth.keycloak.KeycloakAdminClaimsLookup}). It may depend on {@code console}, {@code
 * common} and the rest of {@code auth}, never on {@code organization}, {@code endpoint} or {@code
 * delivery} (Section 5.11, {@code verifyImportHygiene}).
 */
package com.hookrelay.auth.keycloak;
