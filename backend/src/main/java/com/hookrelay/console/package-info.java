/**
 * Cross-cutting primitives of the console API ({@code docs/AUTH_PLAN.md} Section 5.11): its
 * configuration ({@link com.hookrelay.console.ConsoleProperties}), the request-scoped caller
 * ({@link com.hookrelay.console.ConsoleContext}), the permission model of step A.3 ({@link
 * com.hookrelay.console.Permission}, {@link com.hookrelay.console.Role}, {@link
 * com.hookrelay.console.ConsolePermission}) and the interfaces that feature packages call without
 * depending on {@code organization} ({@link com.hookrelay.console.ConsoleMutationGuard}, {@link
 * com.hookrelay.console.ConsoleMembershipQuery} and, from step A.5, {@link
 * com.hookrelay.console.ConsoleAuditLog}).
 *
 * <p>A leaf package: it may depend on {@code com.hookrelay.common}, the JDK and Spring, never on a
 * feature package, so that {@code auth}, {@code organization}, {@code project} and the existing
 * feature packages can all depend on it. {@code verifyImportHygiene} enforces the direction.
 */
package com.hookrelay.console;
