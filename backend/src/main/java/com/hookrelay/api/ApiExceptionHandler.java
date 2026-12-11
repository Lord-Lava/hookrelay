package com.hookrelay.api;

import com.hookrelay.auth.ApiKeyAuthenticationEntryPoint;
import com.hookrelay.auth.AuthenticationRequiredException;
import com.hookrelay.auth.apikey.ApiKeyLimitReachedException;
import com.hookrelay.auth.apikey.ApiKeyNotFoundException;
import com.hookrelay.auth.console.ConsoleAuthenticationEntryPoint;
import com.hookrelay.auth.console.ConsoleAuthenticationRequiredException;
import com.hookrelay.auth.console.ConsoleRateLimitedException;
import com.hookrelay.auth.console.EmailNotVerifiedException;
import com.hookrelay.auth.user.AccountDeletionBlockedException;
import com.hookrelay.auth.user.AccountDeletionNotConfirmedException;
import com.hookrelay.auth.user.ConsoleUserInactiveException;
import com.hookrelay.common.DatabaseUnavailability;
import com.hookrelay.common.InvalidRequestException;
import com.hookrelay.common.PayloadTooLargeException;
import com.hookrelay.common.ProblemTypes;
import com.hookrelay.common.Problems;
import com.hookrelay.delivery.application.DeliveryNotFoundException;
import com.hookrelay.delivery.application.EndpointDisabledException;
import com.hookrelay.delivery.application.InvalidDeliveryStateException;
import com.hookrelay.delivery.application.ReplayKeyConflictException;
import com.hookrelay.delivery.application.ReplayRateLimitedException;
import com.hookrelay.endpoint.application.EndpointAlreadyExistsException;
import com.hookrelay.endpoint.application.EndpointCapacityException;
import com.hookrelay.endpoint.application.EndpointNotFoundException;
import com.hookrelay.endpoint.application.SubscriptionCapacityException;
import com.hookrelay.endpoint.application.SubscriptionNotFoundException;
import com.hookrelay.event.application.EventNotFoundException;
import com.hookrelay.event.application.IdempotencyConflictException;
import com.hookrelay.organization.application.AlreadyMemberException;
import com.hookrelay.organization.application.ConfirmationMismatchException;
import com.hookrelay.organization.application.InsufficientRoleException;
import com.hookrelay.organization.application.InvitationAddressUnavailableException;
import com.hookrelay.organization.application.InvitationEmailMismatchException;
import com.hookrelay.organization.application.InvitationInvalidException;
import com.hookrelay.organization.application.InvitationLimitReachedException;
import com.hookrelay.organization.application.InvitationNotFoundException;
import com.hookrelay.organization.application.LastOwnerException;
import com.hookrelay.organization.application.MemberNotFoundException;
import com.hookrelay.organization.application.MembershipLimitReachedException;
import com.hookrelay.organization.application.OrganizationLimitReachedException;
import com.hookrelay.organization.application.OrganizationNotFoundException;
import com.hookrelay.project.application.ProjectAlreadyExistsException;
import com.hookrelay.project.application.ProjectLimitReachedException;
import com.hookrelay.project.application.ProjectNotFoundException;
import com.hookrelay.security.SigningUnavailableException;
import com.hookrelay.security.ssrf.SsrfValidationException;
import java.net.URI;
import java.sql.SQLException;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.TypeMismatchException;
import org.springframework.dao.DataAccessException;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.dao.TransientDataAccessException;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.MediaType;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.jdbc.CannotGetJdbcConnectionException;
import org.springframework.security.web.firewall.RequestRejectedException;
import org.springframework.transaction.CannotCreateTransactionException;
import org.springframework.transaction.TransactionSystemException;
import org.springframework.validation.FieldError;
import org.springframework.web.HttpMediaTypeNotSupportedException;
import org.springframework.web.HttpRequestMethodNotSupportedException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.context.request.WebRequest;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;
import org.springframework.web.servlet.mvc.method.annotation.ResponseEntityExceptionHandler;
import org.springframework.web.servlet.resource.NoResourceFoundException;

/**
 * Maps every exception that leaves a controller to an RFC 9457 {@code application/problem+json}
 * response with the shape built by {@link Problems}.
 *
 * <p>Extending {@link ResponseEntityExceptionHandler} keeps Spring MVC's own mappings (404, 405,
 * 415, 400 for unreadable bodies, type mismatches and validation failures, and the rest of its
 * list) and makes Spring Boot's default {@code ProblemDetailsExceptionHandler} back off, so this is
 * the only controller advice and no ordering is needed. Spring selects the handler whose declared
 * exception type is closest to the thrown one, so the catch-all {@link #handleUnexpected} never
 * shadows the inherited mappings or the specific handlers below.
 *
 * <p>Client-error details are fixed sentences or carry only server-side constants. Request content
 * is never echoed, and unexpected exceptions return a generic 500 detail: their messages, class
 * names, SQL and stack traces are logged, never sent. A temporary database unavailability ({@link
 * DatabaseUnavailability}) is a fast {@code 503} with {@code Retry-After} instead of a 500.
 */
@RestControllerAdvice
public class ApiExceptionHandler extends ResponseEntityExceptionHandler {

  static final String UNEXPECTED_ERROR_DETAIL = "An unexpected error occurred";

  /** Detail of a header or parameter the HTTP firewall refused while a handler read it. */
  static final String REQUEST_REJECTED_DETAIL = "Request header or parameter is not acceptable";

  /** SQLSTATE {@code check_violation}, which the last-owner trigger raises. */
  static final String CHECK_VIOLATION = "23514";

  /** The constraint the deferred last-owner trigger names (V28, decision D-A10). */
  static final String LAST_OWNER_CONSTRAINT = "ck_organization_has_owner";

  /** The extension of an account deletion's last-owner 409 (step A.7). */
  static final String ORGANIZATION_IDS = "organizationIds";

  /** Causes {@link #lastOwnerViolation} reads at most. */
  static final int MAX_CAUSE_DEPTH = 16;

  /** {@code Retry-After} of the signing 503: the key is configuration, so retry less eagerly. */
  static final int SIGNING_RETRY_AFTER_SECONDS = 5;

  private static final Logger LOG = LoggerFactory.getLogger(ApiExceptionHandler.class);

  // ==================== INHERITED SPRING MVC MAPPINGS ====================

  @Override
  protected ResponseEntity<Object> handleMethodArgumentNotValid(
      MethodArgumentNotValidException exception,
      HttpHeaders headers,
      HttpStatusCode status,
      WebRequest request) {
    Map<String, String> errors = new LinkedHashMap<>();
    for (FieldError error : exception.getBindingResult().getFieldErrors()) {
      errors.putIfAbsent(error.getField(), error.getDefaultMessage());
    }
    ProblemDetail problem = Problems.of(status, "Request validation failed");
    problem.setProperty("errors", errors);
    return handleExceptionInternal(exception, problem, headers, status, request);
  }

  @Override
  protected ResponseEntity<Object> handleHttpMessageNotReadable(
      HttpMessageNotReadableException exception,
      HttpHeaders headers,
      HttpStatusCode status,
      WebRequest request) {
    return handleExceptionInternal(
        exception, Problems.of(status, "Request body is not valid JSON"), headers, status, request);
  }

  /** Names the parameter (a server-side constant) but never echoes the rejected value. */
  @Override
  protected ResponseEntity<Object> handleTypeMismatch(
      TypeMismatchException exception,
      HttpHeaders headers,
      HttpStatusCode status,
      WebRequest request) {
    String name =
        exception instanceof MethodArgumentTypeMismatchException argument
            ? argument.getName()
            : exception.getPropertyName();
    String detail =
        name == null
            ? "A request parameter has an invalid value"
            : "Request parameter '" + name + "' has an invalid value";
    return handleExceptionInternal(
        exception, Problems.of(status, detail), headers, status, request);
  }

  /** The default detail echoes the request path. */
  @Override
  protected ResponseEntity<Object> handleNoResourceFoundException(
      NoResourceFoundException exception,
      HttpHeaders headers,
      HttpStatusCode status,
      WebRequest request) {
    return handleExceptionInternal(
        exception,
        Problems.of(status, "The requested resource does not exist"),
        headers,
        status,
        request);
  }

  /** The default detail echoes the request method; the {@code Allow} header is kept. */
  @Override
  protected ResponseEntity<Object> handleHttpRequestMethodNotSupported(
      HttpRequestMethodNotSupportedException exception,
      HttpHeaders headers,
      HttpStatusCode status,
      WebRequest request) {
    return handleExceptionInternal(
        exception,
        Problems.of(status, "The request method is not supported for this resource"),
        headers,
        status,
        request);
  }

  /** The default detail echoes the request content type; the {@code Accept} header is kept. */
  @Override
  protected ResponseEntity<Object> handleHttpMediaTypeNotSupported(
      HttpMediaTypeNotSupportedException exception,
      HttpHeaders headers,
      HttpStatusCode status,
      WebRequest request) {
    return handleExceptionInternal(
        exception,
        Problems.of(status, "The request content type is not supported"),
        headers,
        status,
        request);
  }

  /** Gives every inherited {@code ProblemDetail} body the shared {@code type} and timestamp. */
  @Override
  protected ResponseEntity<Object> createResponseEntity(
      Object body, HttpHeaders headers, HttpStatusCode statusCode, WebRequest request) {
    if (body instanceof ProblemDetail problem) {
      Problems.complete(problem);
    }
    return super.createResponseEntity(body, headers, statusCode, request);
  }

  // ==================== CLIENT ERRORS ====================

  @ExceptionHandler(InvalidRequestException.class)
  public ResponseEntity<ProblemDetail> handleInvalidRequest(InvalidRequestException exception) {
    return problem(HttpStatus.BAD_REQUEST, exception.getMessage());
  }

  @ExceptionHandler(PayloadTooLargeException.class)
  public ResponseEntity<ProblemDetail> handlePayloadTooLarge(PayloadTooLargeException exception) {
    return problem(HttpStatus.CONTENT_TOO_LARGE, exception.getMessage());
  }

  /** Registration-time SSRF rejections carry fixed messages ({@code DefaultSsrfUrlValidator}). */
  @ExceptionHandler(SsrfValidationException.class)
  public ResponseEntity<ProblemDetail> handleSsrfValidation(SsrfValidationException exception) {
    return problem(HttpStatus.BAD_REQUEST, exception.getMessage());
  }

  @ExceptionHandler(IdempotencyConflictException.class)
  public ResponseEntity<ProblemDetail> handleIdempotencyConflict(
      IdempotencyConflictException exception) {
    return problem(HttpStatus.CONFLICT, exception.getMessage());
  }

  @ExceptionHandler(EndpointNotFoundException.class)
  public ResponseEntity<ProblemDetail> handleEndpointNotFound(EndpointNotFoundException exception) {
    return problem(HttpStatus.NOT_FOUND, exception.getMessage());
  }

  /** A duplicate endpoint URL, or a project or endpoint at its capacity (audit M-26). */
  @ExceptionHandler({
    EndpointAlreadyExistsException.class,
    EndpointCapacityException.class,
    SubscriptionCapacityException.class
  })
  public ResponseEntity<ProblemDetail> handleEndpointAlreadyExists(RuntimeException exception) {
    return problem(HttpStatus.CONFLICT, exception.getMessage());
  }

  @ExceptionHandler(SubscriptionNotFoundException.class)
  public ResponseEntity<ProblemDetail> handleSubscriptionNotFound(
      SubscriptionNotFoundException exception) {
    return problem(HttpStatus.NOT_FOUND, exception.getMessage());
  }

  @ExceptionHandler(DeliveryNotFoundException.class)
  public ResponseEntity<ProblemDetail> handleDeliveryNotFound(DeliveryNotFoundException exception) {
    return problem(HttpStatus.NOT_FOUND, exception.getMessage());
  }

  /** An unknown event and another project's event get the same fixed detail (ADR-023). */
  @ExceptionHandler(EventNotFoundException.class)
  public ResponseEntity<ProblemDetail> handleEventNotFound(EventNotFoundException exception) {
    return problem(HttpStatus.NOT_FOUND, exception.getMessage());
  }

  /**
   * Replay conflicts (ADR-020): the delivery is not dead-lettered or is past its retention window,
   * its endpoint is disabled (a state conflict, ruling X-14), or the {@code Idempotency-Key} was
   * used for this delivery with another request.
   */
  @ExceptionHandler({
    InvalidDeliveryStateException.class,
    EndpointDisabledException.class,
    ReplayKeyConflictException.class
  })
  public ResponseEntity<ProblemDetail> handleReplayConflict(RuntimeException exception) {
    return problem(HttpStatus.CONFLICT, exception.getMessage());
  }

  /** Same headers as the admission filter's project-quota 429. */
  @ExceptionHandler(ReplayRateLimitedException.class)
  public ResponseEntity<ProblemDetail> handleReplayRateLimited(
      ReplayRateLimitedException exception) {
    HttpStatus status = HttpStatus.TOO_MANY_REQUESTS;
    return ResponseEntity.status(status)
        .header(HttpHeaders.RETRY_AFTER, Integer.toString(exception.retryAfterSeconds()))
        .cacheControl(CacheControl.noStore())
        .body(Problems.of(status, exception.getMessage()));
  }

  /**
   * A firewall rejection raised while a handler runs (decision D-A16, ADR-029): {@code
   * StrictHttpFirewall} checks header names, header values and parameter names lazily, when the
   * request's handling reads them, so one with a control character fails inside Spring MVC rather
   * than in Spring Security's filter chain (the URL checks always run there, {@code
   * PathRejectedRequestHandler}). Answered with a 400 {@code BadRequest} problem, never a 500; the
   * exception's message, which can echo the rejected value, is neither logged nor sent.
   */
  @ExceptionHandler(RequestRejectedException.class)
  public ResponseEntity<ProblemDetail> handleRequestRejected() {
    return problem(HttpStatus.BAD_REQUEST, REQUEST_REJECTED_DETAIL);
  }

  /** Same challenge and cache headers as the admission filter's 401 (ADR-016). */
  @ExceptionHandler(AuthenticationRequiredException.class)
  public ResponseEntity<ProblemDetail> handleAuthenticationRequired(
      AuthenticationRequiredException exception) {
    return ResponseEntity.status(HttpStatus.UNAUTHORIZED)
        .header(HttpHeaders.WWW_AUTHENTICATE, ApiKeyAuthenticationEntryPoint.CHALLENGE)
        .cacheControl(CacheControl.noStore())
        .contentType(MediaType.APPLICATION_PROBLEM_JSON)
        .body(Problems.of(HttpStatus.UNAUTHORIZED, exception.getMessage()));
  }

  // ==================== CONSOLE (docs/AUTH_PLAN.md step A.2) ====================

  /**
   * A valid token whose user is not active (deletion pending or deleted): the console chain's 401,
   * with {@code error="invalid_token"} because the token can no longer be used.
   */
  @ExceptionHandler(ConsoleUserInactiveException.class)
  public ResponseEntity<ProblemDetail> handleConsoleUserInactive() {
    return consoleUnauthorized(ConsoleAuthenticationEntryPoint.INVALID_TOKEN_CHALLENGE);
  }

  /** A console handler reached without the console authentication: fails closed with the 401. */
  @ExceptionHandler(ConsoleAuthenticationRequiredException.class)
  public ResponseEntity<ProblemDetail> handleConsoleAuthenticationRequired() {
    return consoleUnauthorized(ConsoleAuthenticationEntryPoint.CHALLENGE);
  }

  /** A console route that requires a verified email, for a user whose email is not verified. */
  @ExceptionHandler(EmailNotVerifiedException.class)
  public ResponseEntity<ProblemDetail> handleEmailNotVerified() {
    HttpStatus status = HttpStatus.FORBIDDEN;
    return ResponseEntity.status(status)
        .cacheControl(CacheControl.noStore())
        .contentType(MediaType.APPLICATION_PROBLEM_JSON)
        .body(
            Problems.of(status, ProblemTypes.EMAIL_NOT_VERIFIED, EmailNotVerifiedException.DETAIL));
  }

  // ==================== CONSOLE (docs/AUTH_PLAN.md step A.3) ====================

  /**
   * An organization, member or project the caller cannot see: unknown, deactivated, another
   * organization's or without a membership of the caller, all with one fixed detail per kind, so a
   * guessed ID discloses nothing.
   */
  @ExceptionHandler({
    OrganizationNotFoundException.class,
    MemberNotFoundException.class,
    ProjectNotFoundException.class,
    InvitationNotFoundException.class
  })
  public ResponseEntity<ProblemDetail> handleConsoleNotFound(RuntimeException exception) {
    return consoleProblem(HttpStatus.NOT_FOUND, null, exception.getMessage());
  }

  /** A member whose role does not allow the action. */
  @ExceptionHandler(InsufficientRoleException.class)
  public ResponseEntity<ProblemDetail> handleInsufficientRole() {
    return consoleProblem(
        HttpStatus.FORBIDDEN, ProblemTypes.INSUFFICIENT_ROLE, InsufficientRoleException.DETAIL);
  }

  /** A change that would leave an organization without an owner. */
  @ExceptionHandler(LastOwnerException.class)
  public ResponseEntity<ProblemDetail> handleLastOwner() {
    return lastOwner();
  }

  /** The user owns the most organizations, or holds the most memberships, allowed. */
  @ExceptionHandler({
    OrganizationLimitReachedException.class,
    MembershipLimitReachedException.class
  })
  public ResponseEntity<ProblemDetail> handleOrganizationLimitReached(RuntimeException exception) {
    return consoleProblem(
        HttpStatus.CONFLICT, ProblemTypes.ORGANIZATION_LIMIT_REACHED, exception.getMessage());
  }

  // ==================== CONSOLE (docs/AUTH_PLAN.md step A.5) ====================

  /** An API key the authorized project does not have: unknown and foreign keys answer alike. */
  @ExceptionHandler(ApiKeyNotFoundException.class)
  public ResponseEntity<ProblemDetail> handleApiKeyNotFound() {
    return consoleProblem(HttpStatus.NOT_FOUND, null, ApiKeyNotFoundException.DETAIL);
  }

  /** The organization holds the most projects, or already has the name in the environment. */
  @ExceptionHandler({ProjectLimitReachedException.class, ProjectAlreadyExistsException.class})
  public ResponseEntity<ProblemDetail> handleProjectConflict(RuntimeException exception) {
    return consoleProblem(HttpStatus.CONFLICT, null, exception.getMessage());
  }

  /** The project holds the most active API keys allowed. */
  @ExceptionHandler(ApiKeyLimitReachedException.class)
  public ResponseEntity<ProblemDetail> handleApiKeyLimitReached() {
    return consoleProblem(
        HttpStatus.CONFLICT,
        ProblemTypes.API_KEY_LIMIT_REACHED,
        ApiKeyLimitReachedException.DETAIL);
  }

  // ==================== CONSOLE (docs/AUTH_PLAN.md step A.4) ====================

  /**
   * An invitation token that cannot be accepted, whatever the reason (unknown, expired, revoked,
   * someone else's, a deactivated organization): one body for all, so it is no oracle.
   */
  @ExceptionHandler(InvitationInvalidException.class)
  public ResponseEntity<ProblemDetail> handleInvitationInvalid() {
    return consoleProblem(
        HttpStatus.NOT_FOUND, ProblemTypes.INVITATION_INVALID, InvitationInvalidException.DETAIL);
  }

  /** The accepting user's verified email is not the invited address. */
  @ExceptionHandler(InvitationEmailMismatchException.class)
  public ResponseEntity<ProblemDetail> handleInvitationEmailMismatch() {
    return consoleProblem(
        HttpStatus.FORBIDDEN,
        ProblemTypes.INVITATION_EMAIL_MISMATCH,
        InvitationEmailMismatchException.DETAIL);
  }

  /** The invitee is a member of the organization already. */
  @ExceptionHandler(AlreadyMemberException.class)
  public ResponseEntity<ProblemDetail> handleAlreadyMember() {
    return consoleProblem(
        HttpStatus.CONFLICT, ProblemTypes.ALREADY_MEMBER, AlreadyMemberException.DETAIL);
  }

  /** The invited address belongs to a verified account that is being deleted. */
  @ExceptionHandler(InvitationAddressUnavailableException.class)
  public ResponseEntity<ProblemDetail> handleInvitationAddressUnavailable() {
    return consoleProblem(
        HttpStatus.CONFLICT,
        ProblemTypes.INVITATION_ADDRESS_UNAVAILABLE,
        InvitationAddressUnavailableException.DETAIL);
  }

  /** The organization holds the most pending invitations allowed. */
  @ExceptionHandler(InvitationLimitReachedException.class)
  public ResponseEntity<ProblemDetail> handleInvitationLimitReached() {
    return consoleProblem(HttpStatus.CONFLICT, null, InvitationLimitReachedException.DETAIL);
  }

  // ==================== CONSOLE (docs/AUTH_PLAN.md step A.7) ====================

  /**
   * An account deletion while the user is the only owner of active organizations: the last-owner
   * 409 with a fixed detail and the extension {@code organizationIds} (their IDs, which the caller
   * may see: it is their owner).
   */
  @ExceptionHandler(AccountDeletionBlockedException.class)
  public ResponseEntity<ProblemDetail> handleAccountDeletionBlocked(
      AccountDeletionBlockedException exception) {
    ResponseEntity<ProblemDetail> response =
        consoleProblem(
            HttpStatus.CONFLICT, ProblemTypes.LAST_OWNER, AccountDeletionBlockedException.DETAIL);
    ProblemDetail problem = Objects.requireNonNull(response.getBody());
    problem.setProperty(ORGANIZATION_IDS, exception.organizationIds());
    return response;
  }

  /** {@code DELETE /v1/console/me} without the exact confirmation header. */
  @ExceptionHandler(AccountDeletionNotConfirmedException.class)
  public ResponseEntity<ProblemDetail> handleAccountDeletionNotConfirmed() {
    return consoleProblem(
        HttpStatus.BAD_REQUEST, null, AccountDeletionNotConfirmedException.DETAIL);
  }

  /** A deactivation whose confirmation is not the organization's name. */
  @ExceptionHandler(ConfirmationMismatchException.class)
  public ResponseEntity<ProblemDetail> handleConfirmationMismatch() {
    return consoleProblem(HttpStatus.BAD_REQUEST, null, ConfirmationMismatchException.DETAIL);
  }

  /**
   * A refused integrity constraint. The deferred last-owner trigger ({@value
   * #LAST_OWNER_CONSTRAINT}, SQLSTATE {@value #CHECK_VIOLATION}) refuses a commit that would leave
   * an active organization without an owner; that is the same 409 as {@link LastOwnerException}.
   * The service checks the rule first under the organization lock, so this is the database's
   * backstop. Any other integrity violation stays a 500, as before step A.3.
   */
  @ExceptionHandler(DataIntegrityViolationException.class)
  public ResponseEntity<?> handleDataIntegrityViolation(
      DataIntegrityViolationException exception, WebRequest request) {
    if (lastOwnerViolation(exception)) {
      LOG.info("Commit refused by {}; answered as last-owner", LAST_OWNER_CONSTRAINT);
      return lastOwner();
    }
    return handleUnexpected(exception, request);
  }

  /**
   * Whether the cause chain holds the last-owner trigger's error: SQLSTATE {@value
   * #CHECK_VIOLATION} and a message naming {@value #LAST_OWNER_CONSTRAINT} (the JDBC driver is a
   * runtime-only dependency, so its constraint field is read from the message, which the trigger
   * writes for that purpose). At most {@value #MAX_CAUSE_DEPTH} causes are read, so a cyclic chain
   * ends.
   */
  static boolean lastOwnerViolation(Throwable failure) {
    Throwable cause = failure;
    for (int depth = 0;
        cause != null && depth < MAX_CAUSE_DEPTH;
        depth++, cause = cause.getCause()) {
      if (cause instanceof SQLException sql
          && CHECK_VIOLATION.equals(sql.getSQLState())
          && sql.getMessage() != null
          && sql.getMessage().contains(LAST_OWNER_CONSTRAINT)) {
        return true;
      }
    }
    return false;
  }

  private static ResponseEntity<ProblemDetail> lastOwner() {
    return consoleProblem(HttpStatus.CONFLICT, ProblemTypes.LAST_OWNER, LastOwnerException.DETAIL);
  }

  /** A console problem: typed {@code type} (or {@code about:blank}), {@code no-store}. */
  private static ResponseEntity<ProblemDetail> consoleProblem(
      HttpStatus status, URI type, String detail) {
    return ResponseEntity.status(status)
        .cacheControl(CacheControl.noStore())
        .contentType(MediaType.APPLICATION_PROBLEM_JSON)
        .body(type == null ? Problems.of(status, detail) : Problems.of(status, type, detail));
  }

  private static ResponseEntity<ProblemDetail> consoleUnauthorized(String challenge) {
    HttpStatus status = HttpStatus.UNAUTHORIZED;
    return ResponseEntity.status(status)
        .header(HttpHeaders.WWW_AUTHENTICATE, challenge)
        .cacheControl(CacheControl.noStore())
        .contentType(MediaType.APPLICATION_PROBLEM_JSON)
        .body(
            Problems.of(
                status,
                ProblemTypes.CONSOLE_AUTHENTICATION_REQUIRED,
                ConsoleAuthenticationEntryPoint.DETAIL));
  }

  // ==================== CONSOLE (docs/AUTH_PLAN.md step A.8) ====================

  /**
   * A console request beyond its user's request window, or a limited action beyond its subject's
   * quota: 429 {@code console-rate-limited} with {@code Retry-After} (the seconds until the window
   * ends) and {@code no-store}.
   */
  @ExceptionHandler(ConsoleRateLimitedException.class)
  public ResponseEntity<ProblemDetail> handleConsoleRateLimited(
      ConsoleRateLimitedException exception) {
    HttpStatus status = HttpStatus.TOO_MANY_REQUESTS;
    return ResponseEntity.status(status)
        .header(HttpHeaders.RETRY_AFTER, Integer.toString(exception.retryAfterSeconds()))
        .cacheControl(CacheControl.noStore())
        .contentType(MediaType.APPLICATION_PROBLEM_JSON)
        .body(
            Problems.of(
                status, ProblemTypes.CONSOLE_RATE_LIMITED, ConsoleRateLimitedException.DETAIL));
  }

  // ==================== SERVER ERRORS ====================

  @ExceptionHandler(SigningUnavailableException.class)
  public ResponseEntity<ProblemDetail> handleSigningUnavailable() {
    return serviceUnavailable(
        "Signing service is temporarily unavailable", SIGNING_RETRY_AFTER_SECONDS);
  }

  /**
   * A temporary database unavailability ({@link DatabaseUnavailability}): the pool had no
   * connection within {@code connection-timeout}, the database is unreachable, or a statement hit a
   * transient failure. Answered at once with {@code 503} and {@code Retry-After} instead of a 500
   * (audit M-32); the exception message, which can carry SQL or host names, is logged by class only
   * and never sent. Integrity violations and other non-transient failures stay 500.
   */
  @ExceptionHandler({CannotGetJdbcConnectionException.class, TransientDataAccessException.class})
  public ResponseEntity<ProblemDetail> handleDatabaseUnavailable(DataAccessException exception) {
    logDatabaseUnavailable(exception);
    return databaseUnavailable();
  }

  /**
   * A {@code @Transactional} method that cannot open its transaction: {@code
   * DataSourceTransactionManager} reports a pool timeout as {@link
   * CannotCreateTransactionException}, not as a {@code DataAccessException}. Only that cause, or a
   * connection lost while the transaction began (a lost-connection SQLSTATE, {@code
   * DatabaseUnavailability}), is a 503; any other failure to begin a transaction is handled as
   * unexpected.
   */
  @ExceptionHandler(CannotCreateTransactionException.class)
  public ResponseEntity<?> handleCannotCreateTransaction(
      CannotCreateTransactionException exception, WebRequest request) {
    if (!DatabaseUnavailability.isTemporary(exception)) {
      return handleUnexpected(exception, request);
    }
    logDatabaseUnavailable(exception);
    return databaseUnavailable();
  }

  /**
   * A connection lost while in use (defect R9.1-D1), for example because pgjdbc's {@code
   * socketTimeout} expired on a database that stopped answering: the statement fails with a {@link
   * DataAccessResourceFailureException} with a lost-connection SQLSTATE such as {@code 08006}, and
   * in a transaction the rollback on the lost connection fails too and replaces it with a {@link
   * TransactionSystemException}. Both are a 503 only when {@link DatabaseUnavailability} classifies
   * them as temporary; every other resource or transaction failure is handled as unexpected,
   * including a {@code COMMIT} whose reply was lost (its outcome is unknown).
   */
  @ExceptionHandler({DataAccessResourceFailureException.class, TransactionSystemException.class})
  public ResponseEntity<?> handleConnectionLost(RuntimeException exception, WebRequest request) {
    if (!DatabaseUnavailability.isTemporary(exception)) {
      return handleUnexpected(exception, request);
    }
    logDatabaseUnavailable(exception);
    return databaseUnavailable();
  }

  /**
   * Any other exception is a server fault, including a violated internal argument check: client
   * errors are the typed exceptions above. It is logged with its stack trace and answered with a
   * generic 500.
   */
  @ExceptionHandler(Exception.class)
  public ResponseEntity<Object> handleUnexpected(Exception exception, WebRequest request) {
    LOG.error("Unexpected exception while handling a request", exception);
    HttpStatus status = HttpStatus.INTERNAL_SERVER_ERROR;
    return handleExceptionInternal(
        exception,
        Problems.of(status, UNEXPECTED_ERROR_DETAIL),
        new HttpHeaders(),
        status,
        request);
  }

  private static ResponseEntity<ProblemDetail> problem(HttpStatus status, String detail) {
    return ResponseEntity.status(status).body(Problems.of(status, detail));
  }

  private static ResponseEntity<ProblemDetail> databaseUnavailable() {
    return serviceUnavailable(
        DatabaseUnavailability.DETAIL, DatabaseUnavailability.RETRY_AFTER_SECONDS);
  }

  private static ResponseEntity<ProblemDetail> serviceUnavailable(
      String detail, int retryAfterSeconds) {
    HttpStatus status = HttpStatus.SERVICE_UNAVAILABLE;
    return ResponseEntity.status(status)
        .header(HttpHeaders.RETRY_AFTER, Integer.toString(retryAfterSeconds))
        .cacheControl(CacheControl.noStore())
        .body(Problems.of(status, detail));
  }

  private static void logDatabaseUnavailable(RuntimeException exception) {
    Throwable cause = exception.getCause();
    LOG.warn(
        "Database unavailable while handling a request: {} (cause {})",
        exception.getClass().getSimpleName(),
        cause == null ? "none" : cause.getClass().getSimpleName());
  }
}
