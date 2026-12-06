/**
 * Projects of an organization ({@code docs/AUTH_PLAN.md} step A.5): the machine API's tenant
 * (ADR-005), listed, created, read and renamed through the console ({@code api}, {@code
 * application}, {@code repository}, {@code domain}).
 *
 * <p>It may depend on {@code console} (the permission annotation, {@code ConsoleContext}, {@code
 * ConsoleMutationGuard}, {@code ConsoleAuditLog}), {@code auth} and {@code common}, never on {@code
 * organization} (Section 5.11, enforced by {@code verifyImportHygiene}); {@code organization}
 * implements the console interfaces it calls.
 */
package com.hookrelay.project;
