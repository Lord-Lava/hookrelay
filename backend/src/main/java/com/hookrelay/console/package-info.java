/**
 * Cross-cutting primitives of the console API ({@code docs/AUTH_PLAN.md} Section 5.11): its
 * configuration ({@link com.hookrelay.console.ConsoleProperties}) and the request-scoped caller
 * ({@link com.hookrelay.console.ConsoleContext}); A.3 adds permissions and roles.
 *
 * <p>A leaf package: it may depend on {@code com.hookrelay.common}, the JDK and Spring, never on a
 * feature package, so that {@code auth}, {@code organization}, {@code project} and the existing
 * feature packages can all depend on it.
 */
package com.hookrelay.console;
