/**
 * The HTTP error contract: {@link com.hookrelay.api.ApiExceptionHandler} maps every exception that
 * leaves a controller to an RFC 9457 problem response.
 *
 * <p>This package is feature-neutral glue at the edge of the application. It may depend on the
 * exception types of feature packages and on {@code com.hookrelay.common}; no feature package may
 * depend on it, and {@code common} never does (the package-direction rule of {@code
 * verifyImportHygiene}, ruling X-09).
 */
package com.hookrelay.api;
