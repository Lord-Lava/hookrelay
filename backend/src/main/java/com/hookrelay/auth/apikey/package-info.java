/**
 * Project API keys managed by dashboard users ({@code docs/AUTH_PLAN.md} step A.5, Section 5.8):
 * generation ({@link com.hookrelay.auth.apikey.ApiKeyGenerator}), the tenant-scoped SQL, the
 * create, list and revoke service and its console routes ({@code api}). API keys are authentication
 * material, so this package lives in {@code auth}: it may depend on {@code console} (the permission
 * annotation, {@code ConsoleContext}, {@code ConsoleMutationGuard}, {@code ConsoleAuditLog}),
 * {@code common} and the rest of {@code auth}, never on {@code organization}, {@code endpoint} or
 * {@code delivery} (Section 5.11, {@code verifyImportHygiene}).
 */
package com.hookrelay.auth.apikey;
