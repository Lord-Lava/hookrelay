package com.hookrelay.auth.console;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * Exempts a console handler from the verified-email rule of {@link ConsoleUserInterceptor} (step
 * A.2 of {@code docs/AUTH_PLAN.md}, H.5). Used only on {@code GET /v1/console/me} (A.2) and {@code
 * DELETE /v1/console/me} (A.7); step A.3's permission-coverage check fails start-up when it appears
 * on any other handler.
 */
@Documented
@Target(ElementType.METHOD)
@Retention(RetentionPolicy.RUNTIME)
public @interface AllowUnverifiedEmail {}
