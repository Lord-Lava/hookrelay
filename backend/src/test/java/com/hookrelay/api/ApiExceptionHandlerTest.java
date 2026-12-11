package com.hookrelay.api;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.hookrelay.auth.AuthenticationRequiredException;
import com.hookrelay.auth.apikey.ApiKeyLimitReachedException;
import com.hookrelay.auth.apikey.ApiKeyNotFoundException;
import com.hookrelay.auth.user.AccountDeletionBlockedException;
import com.hookrelay.auth.user.AccountDeletionNotConfirmedException;
import com.hookrelay.common.InvalidRequestException;
import com.hookrelay.common.PayloadTooLargeException;
import com.hookrelay.common.pagination.InvalidCursorException;
import com.hookrelay.endpoint.application.SubscriptionCapacityException;
import com.hookrelay.event.application.EventNotFoundException;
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
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import java.net.SocketTimeoutException;
import java.net.URI;
import java.sql.SQLException;
import java.sql.SQLTransientConnectionException;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.dao.CannotAcquireLockException;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.dao.TransientDataAccessResourceException;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.BadSqlGrammarException;
import org.springframework.jdbc.CannotGetJdbcConnectionException;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.transaction.CannotCreateTransactionException;
import org.springframework.transaction.TransactionSystemException;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

/**
 * Unit tests for {@link ApiExceptionHandler}: a standalone {@link MockMvc} (no Spring context, no
 * containers) routes a test-only controller's exceptions through the handler, so the status, the
 * {@code application/problem+json} body and the absence of internal details are asserted as a
 * client sees them. The real-server behaviour of the inherited Spring MVC mappings is proven by
 * {@code HttpSecurityIntegrationTest}.
 */
@ExtendWith(MockitoExtension.class)
class ApiExceptionHandlerTest {

  private static final String INTERNAL_MESSAGE =
      "SELECT key_hash FROM api_keys WHERE key_prefix = 'hr_live_internal'";
  private static final String GENERIC_500_DETAIL = "An unexpected error occurred";
  private static final UUID BLOCKING_FIRST =
      UUID.fromString("10000000-0000-4000-8000-000000000001");
  private static final UUID BLOCKING_SECOND =
      UUID.fromString("20000000-0000-4000-8000-000000000002");

  private final ApiExceptionHandler handler = new ApiExceptionHandler();
  private MockMvc mockMvc;

  @BeforeEach
  void setUp() {
    mockMvc =
        MockMvcBuilders.standaloneSetup(new ThrowingController())
            .setControllerAdvice(handler)
            .build();
  }

  // ==================== CLIENT ERROR TESTS ====================

  @Test
  void givenInvalidRequestException_whenHandled_thenReturns400ProblemWithDetail() throws Exception {
    // Given
    String path = "/test/invalid-request";

    // When
    ResultActions result = mockMvc.perform(get(path));

    // Then
    assertProblem(result, 400, "Bad Request")
        .andExpect(jsonPath("$.detail").value(ThrowingController.INVALID_REQUEST_DETAIL));
  }

  @Test
  void givenPayloadTooLargeException_whenHandled_thenReturns413Problem() throws Exception {
    // Given
    String path = "/test/payload-too-large";

    // When
    ResultActions result = mockMvc.perform(get(path));

    // Then
    assertProblem(result, 413, "Content Too Large")
        .andExpect(jsonPath("$.detail").value(ThrowingController.PAYLOAD_TOO_LARGE_DETAIL));
  }

  @Test
  void givenSubscriptionCapacityException_whenHandled_thenReturns409WithTheLimitOnly()
      throws Exception {
    // Given: an endpoint at its subscription limit (audit M-26)
    String path = "/test/subscription-capacity";

    // When
    ResultActions result = mockMvc.perform(get(path));

    // Then
    assertProblem(result, 409, "Conflict")
        .andExpect(jsonPath("$.detail").value("Endpoint subscription limit of 100 reached"));
  }

  @Test
  void givenInvalidCursorException_whenHandled_thenReturns400WithFixedDetail() throws Exception {
    // Given: a cursor the read API refused (remediation step R7.1)
    String path = "/test/invalid-cursor";

    // When
    ResultActions result = mockMvc.perform(get(path));

    // Then
    assertProblem(result, 400, "Bad Request")
        .andExpect(jsonPath("$.detail").value("Invalid cursor"));
  }

  @Test
  void givenEventNotFoundException_whenHandled_thenReturns404WithFixedDetail() throws Exception {
    // Given: an unknown event or another project's event (remediation step R7.1)
    String path = "/test/event-not-found";

    // When
    ResultActions result = mockMvc.perform(get(path));

    // Then
    assertProblem(result, 404, "Not Found")
        .andExpect(jsonPath("$.detail").value("Event not found"));
  }

  @Test
  void givenSsrfValidationException_whenHandled_thenReturns400WithFixedMessage() throws Exception {
    // Given
    String path = "/test/ssrf";

    // When
    ResultActions result = mockMvc.perform(get(path));

    // Then
    assertProblem(result, 400, "Bad Request")
        .andExpect(jsonPath("$.detail").value("URL host is not allowed"));
  }

  @Test
  void givenMethodArgumentNotValid_whenHandled_thenKeepsErrorsMap() throws Exception {
    // Given
    String body = "{\"name\":\" \"}";

    // When
    ResultActions result =
        mockMvc.perform(
            post("/test/validated").contentType(MediaType.APPLICATION_JSON).content(body));

    // Then
    assertProblem(result, 400, "Bad Request")
        .andExpect(jsonPath("$.detail").value("Request validation failed"))
        .andExpect(jsonPath("$.errors.name").value("name is required"));
  }

  @Test
  void givenMalformedJson_whenHandled_thenReturns400InvalidJson() throws Exception {
    // Given
    String body = "{\"name\":";

    // When
    ResultActions result =
        mockMvc.perform(
            post("/test/validated").contentType(MediaType.APPLICATION_JSON).content(body));

    // Then
    assertProblem(result, 400, "Bad Request")
        .andExpect(jsonPath("$.detail").value("Request body is not valid JSON"));
  }

  @Test
  void givenNonUuidPathVariable_whenHandled_thenReturns400WithoutEchoingTheValue()
      throws Exception {
    // Given
    String rejectedValue = "not-a-uuid-<script>";

    // When
    ResultActions result = mockMvc.perform(get("/test/items/{id}", rejectedValue));

    // Then
    // (only the RFC 9457 instance member identifies the request, as the encoded request URI)
    assertProblem(result, 400, "Bad Request")
        .andExpect(jsonPath("$.detail").value("Request parameter 'id' has an invalid value"))
        .andExpect(jsonPath("$.instance").value("/test/items/not-a-uuid-%3Cscript%3E"));
  }

  // ==================== UNEXPECTED ERROR TESTS ====================

  @Test
  void givenIllegalArgumentException_whenHandled_thenReturns500WithoutMessageEcho()
      throws Exception {
    // Given
    String path = "/test/illegal-argument";

    // When
    ResultActions result = mockMvc.perform(get(path));

    // Then
    assertProblem(result, 500, "Internal Server Error")
        .andExpect(jsonPath("$.detail").value(GENERIC_500_DETAIL));
    assertThat(body(result)).doesNotContain(INTERNAL_MESSAGE, "api_keys", "IllegalArgument");
  }

  @Test
  void givenRuntimeException_whenHandled_thenReturns500ProblemJsonWithoutInternalDetails()
      throws Exception {
    // Given
    String path = "/test/runtime";

    // When
    ResultActions result = mockMvc.perform(get(path));

    // Then
    assertProblem(result, 500, "Internal Server Error")
        .andExpect(jsonPath("$.detail").value(GENERIC_500_DETAIL));
    assertThat(body(result))
        .doesNotContain(
            INTERNAL_MESSAGE,
            "SELECT",
            "IllegalStateException",
            "java.",
            "com.hookrelay",
            "\tat ",
            "trace",
            "exception");
  }

  // ==================== DATABASE UNAVAILABLE TESTS ====================

  @Test
  void givenCannotGetJdbcConnection_whenHandled_then503WithRetryAfter() throws Exception {
    // Given
    String path = "/test/database/cannot-get-connection";

    // When
    ResultActions result = mockMvc.perform(get(path));

    // Then
    assertDatabaseUnavailable(result);
  }

  @ParameterizedTest
  @ValueSource(strings = {"query-timeout", "cannot-acquire-lock", "transient-resource"})
  void givenTransientDataAccess_whenHandled_then503(String kind) throws Exception {
    // Given
    String path = "/test/database/" + kind;

    // When
    ResultActions result = mockMvc.perform(get(path));

    // Then
    assertDatabaseUnavailable(result);
  }

  @Test
  void givenCannotCreateTransactionAfterPoolTimeout_whenHandled_then503WithRetryAfter()
      throws Exception {
    // Given
    String path = "/test/database/cannot-create-transaction-pool-timeout";

    // When
    ResultActions result = mockMvc.perform(get(path));

    // Then
    assertDatabaseUnavailable(result);
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "connection-lost",
        "cannot-create-transaction-connection-lost",
        "rollback-after-connection-lost"
      })
  void givenConnectionLostWhileInUse_whenHandled_then503WithRetryAfter(String kind)
      throws Exception {
    // Given: pgjdbc's socketTimeout expired on a database that stopped answering (SQLSTATE 08006)
    String path = "/test/database/" + kind;

    // When
    ResultActions result = mockMvc.perform(get(path));

    // Then
    assertDatabaseUnavailable(result);
  }

  @Test
  void givenDataIntegrityViolation_whenHandled_thenNotMappedTo503() throws Exception {
    // Given
    String path = "/test/database/data-integrity-violation";

    // When
    ResultActions result = mockMvc.perform(get(path));

    // Then
    assertGeneric500WithoutRetryAfter(result);
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "duplicate-key",
        "bad-sql-grammar",
        "resource-failure",
        "cannot-create-transaction-other-cause",
        "rollback-failed"
      })
  void givenOtherNonTransientDatabaseFailure_whenHandled_thenGeneric500(String kind)
      throws Exception {
    // Given: non-transient failures, and a transaction that failed without a pool timeout
    String path = "/test/database/" + kind;

    // When
    ResultActions result = mockMvc.perform(get(path));

    // Then
    assertGeneric500WithoutRetryAfter(result);
  }

  // ==================== CONSOLE TESTS (docs/AUTH_PLAN.md steps A.3 to A.5) ====================

  @ParameterizedTest(name = "{0} -> {1} {2}")
  @CsvSource({
    "organization-not-found, 404, about:blank,                                     Organization not found",
    "member-not-found,       404, about:blank,                                     Member not found",
    "project-not-found,      404, about:blank,                                     Project not found",
    "insufficient-role,      403, urn:hookrelay:problem:insufficient-role,         Your role does not allow this action.",
    "last-owner,             409, urn:hookrelay:problem:last-owner,                An organization must keep at least one owner.",
    "organization-limit,     409, urn:hookrelay:problem:organization-limit-reached, Organization limit reached",
    "membership-limit,       409, urn:hookrelay:problem:organization-limit-reached, Membership limit reached",
    "invitation-not-found,   404, about:blank,                                     Invitation not found",
    "invitation-invalid,     404, urn:hookrelay:problem:invitation-invalid,        This invitation is not valid.",
    "email-mismatch,         403, urn:hookrelay:problem:invitation-email-mismatch, This invitation is for a different email address.",
    "already-member,         409, urn:hookrelay:problem:already-member,            The invitee is already a member of this organization.",
    "address-unavailable,    409, urn:hookrelay:problem:invitation-address-unavailable, Invitation cannot be created for this address.",
    "invitation-limit,       409, about:blank,                                     Too many pending invitations",
    "api-key-not-found,      404, about:blank,                                     API key not found",
    "project-limit,          409, about:blank,                                     Project limit reached",
    "project-exists,         409, about:blank,                                     A project with this name and environment already exists",
    "api-key-limit,          409, urn:hookrelay:problem:api-key-limit-reached,     API key limit reached",
    "deletion-not-confirmed, 400, about:blank,                                     The X-Confirm-Delete header must be delete-my-account to delete the account.",
    "confirmation-mismatch,  400, about:blank,                                     The confirmation does not match the organization name"
  })
  void givenConsoleException_whenHandled_thenTypedProblemWithFixedDetailAndNoStore(
      String kind, int status, String type, String detail) throws Exception {
    // When
    ResultActions result = mockMvc.perform(get("/test/console/" + kind));

    // Then
    result
        .andExpect(status().is(status))
        .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
        .andExpect(header().string("Cache-Control", "no-store"))
        .andExpect(jsonPath("$.type").value(type))
        .andExpect(jsonPath("$.status").value(status))
        .andExpect(jsonPath("$.detail").value(detail));
  }

  @Test
  void givenAccountDeletionBlocked_whenHandled_then409LastOwnerWithOrganizationIds()
      throws Exception {
    // When
    ResultActions result = mockMvc.perform(get("/test/console/deletion-blocked"));

    // Then: the last-owner problem with the blocking organizations, in the order given
    result
        .andExpect(status().isConflict())
        .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
        .andExpect(header().string("Cache-Control", "no-store"))
        .andExpect(jsonPath("$.type").value("urn:hookrelay:problem:last-owner"))
        .andExpect(jsonPath("$.detail").value(AccountDeletionBlockedException.DETAIL))
        .andExpect(jsonPath("$.organizationIds[0]").value(BLOCKING_FIRST.toString()))
        .andExpect(jsonPath("$.organizationIds[1]").value(BLOCKING_SECOND.toString()))
        .andExpect(jsonPath("$.organizationIds.length()").value(2));
  }

  @Test
  void givenLastOwnerTriggerRefusedCommit_whenHandled_then409LastOwnerProblem() throws Exception {
    // When: the deferred trigger's error, as the transaction manager translates it at commit
    ResultActions result = mockMvc.perform(get("/test/database/last-owner-trigger"));

    // Then: the same answer as the service's own last-owner check, without the database message
    String body =
        result
            .andExpect(status().isConflict())
            .andExpect(header().string("Cache-Control", "no-store"))
            .andExpect(jsonPath("$.type").value("urn:hookrelay:problem:last-owner"))
            .andExpect(jsonPath("$.detail").value(LastOwnerException.DETAIL))
            .andReturn()
            .getResponse()
            .getContentAsString();
    assertThat(body).doesNotContain("ck_organization_has_owner").doesNotContain("23514");
  }

  @ParameterizedTest
  @ValueSource(strings = {"other-check-violation", "last-owner-message-other-state"})
  void givenOtherIntegrityViolation_whenHandled_thenGeneric500(String kind) throws Exception {
    // Given: a CHECK violation of another constraint, and the constraint's name under another
    // SQLSTATE: neither is the last-owner rule
    String path = "/test/database/" + kind;

    // When
    ResultActions result = mockMvc.perform(get(path));

    // Then
    assertGeneric500WithoutRetryAfter(result);
  }

  @Test
  void givenCyclicCauseChain_whenCheckedForLastOwner_thenFalseAfterBoundedDepth() {
    // Given: two causes that name each other, neither of them the trigger's error
    RuntimeException first = new RuntimeException("first");
    RuntimeException second = new RuntimeException("second", first);
    first.initCause(second);

    // When
    boolean lastOwner =
        ApiExceptionHandler.lastOwnerViolation(
            new DataIntegrityViolationException(INTERNAL_MESSAGE, first));

    // Then: the walk ends at its depth bound instead of looping
    assertThat(lastOwner).isFalse();
  }

  @Test
  void givenLastOwnerErrorDeepInCauseChain_whenChecked_thenFoundWithinBound() {
    // Given: the trigger's error three causes down
    SQLException trigger =
        new SQLException(
            "ERROR: affected organization would have no owner (ck_organization_has_owner)",
            "23514");
    Throwable wrapped =
        new DataIntegrityViolationException(
            "commit", new IllegalStateException("outer", new RuntimeException("inner", trigger)));

    // When
    boolean lastOwner = ApiExceptionHandler.lastOwnerViolation(wrapped);

    // Then
    assertThat(lastOwner).isTrue();
  }

  @Test
  void givenSigningUnavailable_whenHandled_then503WithRetryAfterFiveSeconds() throws Exception {
    // Given
    String path = "/test/signing-unavailable";

    // When
    ResultActions result = mockMvc.perform(get(path));

    // Then
    assertProblem(result, 503, "Service Unavailable")
        .andExpect(jsonPath("$.detail").value("Signing service is temporarily unavailable"))
        .andExpect(header().string("Retry-After", "5"))
        .andExpect(header().string("Cache-Control", "no-store"));
  }

  // ==================== AUTHENTICATION TESTS ====================

  @Test
  void givenAuthenticationRequiredException_whenHandled_thenReturns401WithChallengeHeaders() {
    // Given
    AuthenticationRequiredException exception =
        new AuthenticationRequiredException("Tenant context is not available for this request");

    // When
    ResponseEntity<ProblemDetail> response = handler.handleAuthenticationRequired(exception);

    // Then
    assertThat(response.getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
    assertThat(response.getHeaders().getFirst("WWW-Authenticate"))
        .isEqualTo("ApiKey realm=\"hookrelay\"");
    assertThat(response.getHeaders().getFirst("Cache-Control")).isEqualTo("no-store");
    ProblemDetail problem = response.getBody();
    assertThat(problem).isNotNull();
    assertThat(problem.getType()).isEqualTo(URI.create("about:blank"));
    assertThat(problem.getTitle()).isEqualTo("Unauthorized");
    assertThat(problem.getStatus()).isEqualTo(401);
    assertThat(problem.getDetail()).isEqualTo("Tenant context is not available for this request");
    assertThat(problem.getProperties()).containsKey("timestamp");
    assertThat(response.getHeaders().getContentType())
        .isEqualTo(MediaType.APPLICATION_PROBLEM_JSON);
  }

  // ==================== HELPERS ====================

  /** The database 503: fixed detail, Retry-After 2, no-store, and no exception text. */
  private static void assertDatabaseUnavailable(ResultActions result) throws Exception {
    assertProblem(result, 503, "Service Unavailable")
        .andExpect(jsonPath("$.detail").value("Database is temporarily unavailable"))
        .andExpect(header().string("Retry-After", "2"))
        .andExpect(header().string("Cache-Control", "no-store"));
    assertThat(body(result))
        .doesNotContain(
            INTERNAL_MESSAGE, "SELECT", "HikariPool", "db.internal", "SQLState", "Exception");
  }

  /** The shared problem shape: status, title, {@code type} about:blank and a timestamp. */
  private static ResultActions assertProblem(ResultActions result, int status, String title)
      throws Exception {
    return result
        .andExpect(status().is(status))
        .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
        .andExpect(jsonPath("$.status").value(status))
        .andExpect(jsonPath("$.title").value(title))
        .andExpect(jsonPath("$.type").value("about:blank"))
        .andExpect(jsonPath("$.timestamp").isNotEmpty());
  }

  private static void assertGeneric500WithoutRetryAfter(ResultActions result) throws Exception {
    assertProblem(result, 500, "Internal Server Error")
        .andExpect(jsonPath("$.detail").value(GENERIC_500_DETAIL))
        .andExpect(header().doesNotExist("Retry-After"));
    assertThat(body(result)).doesNotContain(INTERNAL_MESSAGE, "SELECT", "db.internal");
  }

  private static String body(ResultActions result) throws Exception {
    MvcResult mvcResult = result.andReturn();
    return mvcResult.getResponse().getContentAsString();
  }

  /** Test-only controller: each route throws one exception type. */
  @RestController
  static class ThrowingController {

    static final String INVALID_REQUEST_DETAIL = "page must be greater than or equal to 0";
    static final String PAYLOAD_TOO_LARGE_DETAIL =
        "Serialized event data exceeds the configured maximum of 512 bytes.";

    @GetMapping("/test/invalid-request")
    String invalidRequest() {
      throw new InvalidRequestException(INVALID_REQUEST_DETAIL);
    }

    @GetMapping("/test/payload-too-large")
    String payloadTooLarge() {
      throw new PayloadTooLargeException(PAYLOAD_TOO_LARGE_DETAIL);
    }

    @GetMapping("/test/subscription-capacity")
    String subscriptionCapacity() {
      throw new SubscriptionCapacityException(100);
    }

    @GetMapping("/test/invalid-cursor")
    String invalidCursor() {
      throw new InvalidCursorException();
    }

    @GetMapping("/test/event-not-found")
    String eventNotFound() {
      throw new EventNotFoundException();
    }

    @GetMapping("/test/ssrf")
    String ssrf() {
      throw new SsrfValidationException("URL host is not allowed");
    }

    @GetMapping("/test/illegal-argument")
    String illegalArgument() {
      throw new IllegalArgumentException(INTERNAL_MESSAGE);
    }

    @GetMapping("/test/runtime")
    String runtime() {
      throw new IllegalStateException(INTERNAL_MESSAGE, new RuntimeException("root cause"));
    }

    @GetMapping("/test/items/{id}")
    String item(@PathVariable UUID id) {
      return id.toString();
    }

    @PostMapping("/test/validated")
    String validated(@Valid @RequestBody NamedRequest request) {
      return request.name();
    }

    @GetMapping("/test/signing-unavailable")
    String signingUnavailable() {
      throw new SigningUnavailableException();
    }

    @GetMapping("/test/console/{kind}")
    String console(@PathVariable String kind) {
      throw switch (kind) {
        case "organization-not-found" -> new OrganizationNotFoundException();
        case "member-not-found" -> new MemberNotFoundException();
        case "project-not-found" -> new ProjectNotFoundException();
        case "insufficient-role" -> new InsufficientRoleException();
        case "last-owner" -> new LastOwnerException();
        case "organization-limit" -> new OrganizationLimitReachedException();
        case "membership-limit" -> new MembershipLimitReachedException();
        case "invitation-not-found" -> new InvitationNotFoundException();
        case "invitation-invalid" -> new InvitationInvalidException();
        case "email-mismatch" -> new InvitationEmailMismatchException();
        case "already-member" -> new AlreadyMemberException();
        case "address-unavailable" -> new InvitationAddressUnavailableException();
        case "invitation-limit" -> new InvitationLimitReachedException();
        case "api-key-not-found" -> new ApiKeyNotFoundException();
        case "project-limit" -> new ProjectLimitReachedException();
        case "project-exists" -> new ProjectAlreadyExistsException();
        case "api-key-limit" -> new ApiKeyLimitReachedException();
        case "deletion-not-confirmed" -> new AccountDeletionNotConfirmedException();
        case "confirmation-mismatch" -> new ConfirmationMismatchException();
        case "deletion-blocked" ->
            new AccountDeletionBlockedException(List.of(BLOCKING_FIRST, BLOCKING_SECOND));
        default -> new IllegalArgumentException(kind);
      };
    }

    @GetMapping("/test/database/{kind}")
    String database(@PathVariable String kind) {
      SQLTransientConnectionException poolTimeout =
          new SQLTransientConnectionException(
              "HikariPool-1 - Connection is not available, request timed out after 2000ms"
                  + " (jdbc:postgresql://db.internal:5432/hookrelay)");
      SQLException connectionLost =
          new SQLException(
              "An I/O error occurred while sending to the backend. " + INTERNAL_MESSAGE,
              "08006",
              new SocketTimeoutException("Read timed out"));
      throw switch (kind) {
        case "connection-lost" ->
            new DataAccessResourceFailureException(INTERNAL_MESSAGE, connectionLost);
        case "cannot-create-transaction-connection-lost" ->
            new CannotCreateTransactionException(
                "Could not open JDBC Connection for transaction", connectionLost);
        case "rollback-after-connection-lost" ->
            rollbackFailure(
                new DataAccessResourceFailureException(INTERNAL_MESSAGE, connectionLost));
        case "rollback-failed" -> rollbackFailure(null);
        case "cannot-get-connection" ->
            new CannotGetJdbcConnectionException("Failed to obtain JDBC Connection", poolTimeout);
        case "query-timeout" -> new QueryTimeoutException(INTERNAL_MESSAGE);
        case "cannot-acquire-lock" -> new CannotAcquireLockException(INTERNAL_MESSAGE);
        case "transient-resource" -> new TransientDataAccessResourceException(INTERNAL_MESSAGE);
        case "cannot-create-transaction-pool-timeout" ->
            new CannotCreateTransactionException(
                "Could not open JDBC Connection for transaction", poolTimeout);
        case "data-integrity-violation" -> new DataIntegrityViolationException(INTERNAL_MESSAGE);
        case "duplicate-key" -> new DuplicateKeyException(INTERNAL_MESSAGE);
        case "bad-sql-grammar" ->
            new BadSqlGrammarException("query", INTERNAL_MESSAGE, new SQLException("syntax"));
        case "resource-failure" -> new DataAccessResourceFailureException(INTERNAL_MESSAGE);
        case "cannot-create-transaction-other-cause" ->
            new CannotCreateTransactionException(
                "Could not open JDBC Connection for transaction",
                new SQLException(INTERNAL_MESSAGE + " at db.internal"));
        case "last-owner-trigger" ->
            new DataIntegrityViolationException(
                "JDBC commit; ERROR: affected organization would have no owner",
                new SQLException(
                    "ERROR: affected organization would have no owner"
                        + " (ck_organization_has_owner)",
                    "23514"));
        case "other-check-violation" ->
            new DataIntegrityViolationException(
                INTERNAL_MESSAGE,
                new SQLException(
                    "ERROR: new row for relation \"users\" violates check constraint"
                        + " \"ck_users_deletion\"",
                    "23514"));
        case "last-owner-message-other-state" ->
            new DataIntegrityViolationException(
                INTERNAL_MESSAGE,
                new SQLException("ERROR: ck_organization_has_owner is referenced", "23503"));
        default -> new IllegalStateException("unknown kind");
      };
    }
  }

  /** A failed rollback on a connection HikariCP closed, after {@code application} if not null. */
  private static TransactionSystemException rollbackFailure(RuntimeException application) {
    TransactionSystemException rollback =
        new TransactionSystemException(
            "JDBC rollback failed", new SQLException("Connection is closed " + INTERNAL_MESSAGE));
    if (application != null) {
      rollback.initApplicationException(application);
    }
    return rollback;
  }

  record NamedRequest(@NotBlank(message = "name is required") String name) {}
}
