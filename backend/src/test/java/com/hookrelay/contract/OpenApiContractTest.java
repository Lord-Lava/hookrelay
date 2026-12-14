package com.hookrelay.contract;

import static org.assertj.core.api.Assertions.assertThat;

import com.hookrelay.auth.ApiKeyFormat;
import com.hookrelay.auth.apikey.ApiKey;
import com.hookrelay.auth.apikey.ApiKeyGenerator;
import com.hookrelay.auth.apikey.api.ApiKeyConsoleController;
import com.hookrelay.auth.apikey.api.ApiKeyListResponse;
import com.hookrelay.auth.apikey.api.ApiKeyRequest;
import com.hookrelay.auth.apikey.api.ApiKeyResponse;
import com.hookrelay.auth.apikey.api.ApiKeyUserResponse;
import com.hookrelay.auth.apikey.api.CreatedApiKeyResponse;
import com.hookrelay.auth.console.api.AccountDeletionResponse;
import com.hookrelay.auth.console.api.ConsoleMeController;
import com.hookrelay.auth.console.api.ConsoleMeResponse;
import com.hookrelay.auth.console.api.ConsoleMembershipResponse;
import com.hookrelay.common.FanoutBodyCodec;
import com.hookrelay.common.IdempotencyKeys;
import com.hookrelay.common.pagination.PageLimits;
import com.hookrelay.console.ConsoleProperties;
import com.hookrelay.console.Role;
import com.hookrelay.delivery.api.ConsoleDeliveryController;
import com.hookrelay.delivery.api.ConsoleDeliveryReplayController;
import com.hookrelay.delivery.api.DeliveryAttemptListResponse;
import com.hookrelay.delivery.api.DeliveryAttemptResponse;
import com.hookrelay.delivery.api.DeliveryController;
import com.hookrelay.delivery.api.DeliveryCycleListResponse;
import com.hookrelay.delivery.api.DeliveryCycleResponse;
import com.hookrelay.delivery.api.DeliveryListResponse;
import com.hookrelay.delivery.api.DeliveryReplayController;
import com.hookrelay.delivery.api.DeliveryResponse;
import com.hookrelay.delivery.api.ReplayRequest;
import com.hookrelay.delivery.api.ReplayResponse;
import com.hookrelay.delivery.application.DeliveryQueryService;
import com.hookrelay.delivery.domain.AttemptOutcome;
import com.hookrelay.delivery.domain.DeliveryStatus;
import com.hookrelay.delivery.domain.WebhookHeaders;
import com.hookrelay.delivery.transport.SsrfSafeWebhookTransport;
import com.hookrelay.delivery.transport.WebhookTransportProperties;
import com.hookrelay.endpoint.api.ConsoleEndpointController;
import com.hookrelay.endpoint.api.ConsoleEndpointSubscriptionController;
import com.hookrelay.endpoint.api.CreatedEndpointResponse;
import com.hookrelay.endpoint.api.EndpointController;
import com.hookrelay.endpoint.api.EndpointCreateRequest;
import com.hookrelay.endpoint.api.EndpointListResponse;
import com.hookrelay.endpoint.api.EndpointResponse;
import com.hookrelay.endpoint.api.EndpointSubscriptionController;
import com.hookrelay.endpoint.api.EndpointUpdateRequest;
import com.hookrelay.endpoint.api.RotateSecretResponse;
import com.hookrelay.endpoint.api.SubscriptionListResponse;
import com.hookrelay.endpoint.api.SubscriptionResponse;
import com.hookrelay.endpoint.application.EndpointUrls;
import com.hookrelay.event.api.AcceptedEventResponse;
import com.hookrelay.event.api.ConsoleEventController;
import com.hookrelay.event.api.EventController;
import com.hookrelay.event.api.EventResponse;
import com.hookrelay.organization.api.AuditActorResponse;
import com.hookrelay.organization.api.AuditEventListResponse;
import com.hookrelay.organization.api.AuditEventResponse;
import com.hookrelay.organization.api.CreatedInvitationResponse;
import com.hookrelay.organization.api.InvitationAcceptConsoleController;
import com.hookrelay.organization.api.InvitationAcceptRequest;
import com.hookrelay.organization.api.InvitationAcceptResponse;
import com.hookrelay.organization.api.InvitationConsoleController;
import com.hookrelay.organization.api.InvitationCreatorResponse;
import com.hookrelay.organization.api.InvitationDeliveryResponse;
import com.hookrelay.organization.api.InvitationListResponse;
import com.hookrelay.organization.api.InvitationRequest;
import com.hookrelay.organization.api.InvitationResponse;
import com.hookrelay.organization.api.MemberConsoleController;
import com.hookrelay.organization.api.MemberListResponse;
import com.hookrelay.organization.api.MemberResponse;
import com.hookrelay.organization.api.MemberRoleRequest;
import com.hookrelay.organization.api.OrganizationAuditConsoleController;
import com.hookrelay.organization.api.OrganizationConsoleController;
import com.hookrelay.organization.api.OrganizationDeactivationRequest;
import com.hookrelay.organization.api.OrganizationDeactivationResponse;
import com.hookrelay.organization.api.OrganizationListResponse;
import com.hookrelay.organization.api.OrganizationNameRequest;
import com.hookrelay.organization.api.OrganizationResponse;
import com.hookrelay.organization.application.InvitationTokens;
import com.hookrelay.organization.domain.AuditActor;
import com.hookrelay.organization.domain.Invitation;
import com.hookrelay.organization.domain.InvitationStatus;
import com.hookrelay.organization.domain.Organization;
import com.hookrelay.project.api.ProjectConsoleController;
import com.hookrelay.project.api.ProjectCreateRequest;
import com.hookrelay.project.api.ProjectListResponse;
import com.hookrelay.project.api.ProjectNameRequest;
import com.hookrelay.project.api.ProjectResponse;
import com.hookrelay.project.domain.Environment;
import com.hookrelay.project.domain.Project;
import com.hookrelay.testsupport.OpenApiContract;
import com.hookrelay.testsupport.OpenApiContract.Operation;
import com.hookrelay.testsupport.OpenApiContract.SecurityScheme;
import jakarta.validation.constraints.Size;
import java.lang.reflect.RecordComponent;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.junit.platform.commons.support.AnnotationSupport;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.core.annotation.AnnotatedElementUtils;
import org.springframework.web.bind.annotation.RequestMapping;
import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.constructor.SafeConstructor;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Checks {@code docs/openapi.yaml} against the implementation: every controller operation is
 * documented, DTO properties and length limits match, references resolve and OpenAPI 3.1
 * nullability is used.
 *
 * <p>Deliberate extension (remediation step R3.4, audit M-32): every operation must declare a
 * {@code '503'} response that references {@code components.responses.ServiceUnavailable}, which
 * documents the required {@code Retry-After} and {@code Cache-Control} headers. Any operation can
 * meet an exhausted connection pool, in the admission filter or in its handler, and is then
 * answered with that response.
 *
 * <p>Remediation step R7.2 (audit L-04, L-17, L-20, L-24, M-28) makes the document a proven
 * contract. This class holds the reverse half: every documented non-2xx status of every operation
 * and of {@code x-unmatched-requests} maps to named HTTP tests ({@link #PROOFS}, the
 * every-operation proofs and the UUID-route proof), each of which runs the application on a real
 * port and asserts through {@code OpenApiContract}; every problem example is reproduced by a named
 * test; the receiver semantics of {@code webhooks.eventDelivered} map to transport tests. The
 * forward half, every status, header and body an HTTP test sees being documented, is {@code
 * testsupport.OpenApiContract}. Constraints (URL bytes, Idempotency-Key, replay schema, signing
 * headers, webhook envelope) are compared with the code's constants and DTOs.
 */
class OpenApiContractTest {
  private static final String SERVICE_UNAVAILABLE_REF = "#/components/responses/ServiceUnavailable";
  private static final String SIGNING_UNAVAILABLE_REF = "#/components/responses/SigningUnavailable";

  /**
   * The operations that need the signing key and document its 503 (remediation step R7.2), and
   * their console mirrors (step A.6 of {@code docs/AUTH_PLAN.md}).
   */
  private static final Set<String> SIGNING_OPERATIONS =
      Set.of(
          "post /v1/endpoints",
          "post /v1/endpoints/{endpointId}/rotate-secret",
          "post /v1/deliveries/{deliveryId}/replay",
          "post /v1/console/projects/{projectId}/endpoints",
          "post /v1/console/projects/{projectId}/endpoints/{endpointId}/rotate-secret",
          "post /v1/console/projects/{projectId}/deliveries/{deliveryId}/replay");

  private Map<?, ?> spec;

  @BeforeEach
  void parseContract() throws Exception {
    var options = new LoaderOptions();
    options.setAllowDuplicateKeys(false);
    try (var input = Files.newInputStream(Path.of("../docs/openapi.yaml"))) {
      spec = object(new Yaml(new SafeConstructor(options)).load(input));
    }
    assertThat(spec.get("openapi")).isEqualTo("3.1.0");
  }

  private Map<?, ?> object(Object value) {
    assertThat(value).isInstanceOf(Map.class);
    return (Map<?, ?>) value;
  }

  private Map<?, ?> at(Object value, String... path) {
    for (String key : path) value = object(value).get(key);
    return object(value);
  }

  @Test
  void everyControllerOperationIsDocumentedAndEveryResponseHasADescription() {
    Set<String> implemented = new HashSet<>();
    for (Class<?> controller :
        List.of(
            DeliveryController.class,
            DeliveryReplayController.class,
            EndpointController.class,
            EndpointSubscriptionController.class,
            EventController.class,
            ConsoleMeController.class,
            OrganizationConsoleController.class,
            MemberConsoleController.class,
            OrganizationAuditConsoleController.class,
            InvitationConsoleController.class,
            InvitationAcceptConsoleController.class,
            ProjectConsoleController.class,
            ApiKeyConsoleController.class,
            ConsoleEndpointController.class,
            ConsoleEndpointSubscriptionController.class,
            ConsoleEventController.class,
            ConsoleDeliveryController.class,
            ConsoleDeliveryReplayController.class)) {
      var root = AnnotatedElementUtils.findMergedAnnotation(controller, RequestMapping.class);
      assertThat(root).isNotNull();
      for (var method : controller.getDeclaredMethods()) {
        var mapping = AnnotatedElementUtils.findMergedAnnotation(method, RequestMapping.class);
        if (mapping == null) continue;
        String[] suffixes = mapping.path().length == 0 ? new String[] {""} : mapping.path();
        for (String prefix : root.path()) {
          for (String suffix : suffixes) {
            for (var verb : mapping.method())
              implemented.add(verb.name().toLowerCase() + " " + prefix + suffix);
          }
        }
      }
    }
    Set<String> documented = new HashSet<>();
    at(spec, "paths")
        .forEach((path, methods) ->
            object(methods)
                .forEach((verb, operation) -> {
                  documented.add(verb + " " + path);
                  at(operation, "responses")
                      .values()
                      .forEach(response -> {
                        var resolved = resolve(object(response));
                        assertThat(resolved.get("description")).isInstanceOf(String.class);
                        assertThat(resolved.get("description").toString()).isNotBlank();
                      });
                }));
    assertThat(documented).containsExactlyInAnyOrderElementsOf(implemented);
  }

  @Test
  void schemaPropertiesMatchPublicDtos() {
    var schemas = at(spec, "components", "schemas");
    Map.ofEntries(
            Map.entry("WebhookEndpoint", EndpointResponse.class),
            Map.entry("CreatedEndpointResult", CreatedEndpointResponse.class),
            Map.entry("RotateSecretResult", RotateSecretResponse.class),
            Map.entry("EndpointSubscription", SubscriptionResponse.class),
            Map.entry("SubscriptionListResponse", SubscriptionListResponse.class),
            Map.entry("CreateEndpointRequest", EndpointCreateRequest.class),
            Map.entry("UpdateEndpointRequest", EndpointUpdateRequest.class),
            Map.entry("ReplayRequest", ReplayRequest.class),
            Map.entry("ReplayResponse", ReplayResponse.class),
            Map.entry("Delivery", DeliveryResponse.class),
            Map.entry("DeliveryListResponse", DeliveryListResponse.class),
            Map.entry("DeliveryAttempt", DeliveryAttemptResponse.class),
            Map.entry("DeliveryAttemptListResponse", DeliveryAttemptListResponse.class),
            Map.entry("DeliveryCycle", DeliveryCycleResponse.class),
            Map.entry("DeliveryCycleListResponse", DeliveryCycleListResponse.class),
            Map.entry("Event", EventResponse.class),
            Map.entry("ConsoleMe", ConsoleMeResponse.class),
            Map.entry("ConsoleMembership", ConsoleMembershipResponse.class),
            Map.entry("AccountDeletionPending", AccountDeletionResponse.class),
            Map.entry("Organization", OrganizationResponse.class),
            Map.entry("OrganizationDeactivationRequest", OrganizationDeactivationRequest.class),
            Map.entry("OrganizationDeactivation", OrganizationDeactivationResponse.class),
            Map.entry("OrganizationList", OrganizationListResponse.class),
            Map.entry("OrganizationNameRequest", OrganizationNameRequest.class),
            Map.entry("Member", MemberResponse.class),
            Map.entry("MemberList", MemberListResponse.class),
            Map.entry("MemberRoleRequest", MemberRoleRequest.class),
            Map.entry("AuditActor", AuditActorResponse.class),
            Map.entry("AuditEvent", AuditEventResponse.class),
            Map.entry("AuditEventList", AuditEventListResponse.class),
            Map.entry("InvitationRequest", InvitationRequest.class),
            Map.entry("Invitation", InvitationResponse.class),
            Map.entry("InvitationCreator", InvitationCreatorResponse.class),
            Map.entry("InvitationDelivery", InvitationDeliveryResponse.class),
            Map.entry("CreatedInvitation", CreatedInvitationResponse.class),
            Map.entry("InvitationList", InvitationListResponse.class),
            Map.entry("InvitationAcceptRequest", InvitationAcceptRequest.class),
            Map.entry("InvitationAccepted", InvitationAcceptResponse.class),
            Map.entry("Project", ProjectResponse.class),
            Map.entry("ProjectList", ProjectListResponse.class),
            Map.entry("ProjectCreateRequest", ProjectCreateRequest.class),
            Map.entry("ProjectNameRequest", ProjectNameRequest.class),
            Map.entry("ApiKey", ApiKeyResponse.class),
            Map.entry("ApiKeyUser", ApiKeyUserResponse.class),
            Map.entry("ApiKeyList", ApiKeyListResponse.class),
            Map.entry("ApiKeyRequest", ApiKeyRequest.class),
            Map.entry("CreatedApiKey", CreatedApiKeyResponse.class))
        .forEach((name, dto) -> propertiesMatch(object(schemas.get(name)), dto));
    propertiesMatch(
        at(
            spec,
            "paths",
            "/v1/endpoints",
            "get",
            "responses",
            "200",
            "content",
            "application/json",
            "schema"),
        EndpointListResponse.class);
    propertiesMatch(
        at(
            spec,
            "paths",
            "/v1/events",
            "post",
            "responses",
            "202",
            "content",
            "application/json",
            "schema"),
        AcceptedEventResponse.class);
  }

  private void propertiesMatch(Map<?, ?> schema, Class<?> dto) {
    var fields =
        Arrays.stream(dto.getRecordComponents()).map(component -> component.getName()).toList();
    assertThat(at(schema, "properties").keySet().stream().map(Object::toString).toList())
        .containsExactlyInAnyOrderElementsOf(fields);
  }

  @Test
  void requestLengthConstraintsMatchBoundaryValidation() throws Exception {
    for (var entry :
        Map.of(
                "CreateEndpointRequest",
                EndpointCreateRequest.class,
                "UpdateEndpointRequest",
                EndpointUpdateRequest.class)
            .entrySet()) {
      for (var field : new String[] {"url", "description"}) {
        var limit = entry.getValue().getDeclaredField(field).getAnnotation(Size.class);
        assertThat(
                at(spec, "components", "schemas", entry.getKey(), "properties", field)
                    .get("maxLength"))
            .isEqualTo(limit.max());
      }
    }
  }

  @Test
  void givenEveryOperation_whenContractRead_thenDeclaresServiceUnavailableWithRetryAfter() {
    // Given
    List<String> operations = new ArrayList<>();
    List<String> missing = new ArrayList<>();
    at(spec, "paths")
        .forEach((path, methods) ->
            object(methods)
                .forEach((verb, operation) -> {
                  operations.add(verb + " " + path);
                  Object unavailable = at(operation, "responses").get("503");
                  String expected =
                      SIGNING_OPERATIONS.contains(verb + " " + path)
                          ? SIGNING_UNAVAILABLE_REF
                          : SERVICE_UNAVAILABLE_REF;
                  if (!(unavailable instanceof Map<?, ?> response)
                      || !expected.equals(response.get("$ref"))) {
                    missing.add(verb + " " + path);
                  }
                }));

    // When
    var headers = at(spec, "components", "responses", "ServiceUnavailable", "headers");
    var signingHeaders = at(spec, "components", "responses", "SigningUnavailable", "headers");

    // Then: 19 machine operations and the console's 40 (step A.2 of docs/AUTH_PLAN.md adds one,
    // A.3 eight, A.4 four, A.5 seven, A.6 the 18 mirrors of the machine project routes, A.7 the
    // account deletion and the organization deactivation)
    assertThat(operations).hasSize(OpenApiContract.operations().size());
    assertThat(OpenApiContract.operations(SecurityScheme.API_KEY)).hasSize(19);
    assertThat(OpenApiContract.operations(SecurityScheme.CONSOLE_BEARER)).hasSize(40);
    assertThat(missing).isEmpty();
    for (var declared : List.of(headers, signingHeaders)) {
      assertThat(at(declared, "Retry-After").get("required")).isEqualTo(true);
      assertThat(at(declared, "Cache-Control").get("required")).isEqualTo(true);
    }
    assertThat(
            at(
                spec,
                "components",
                "responses",
                "ServiceUnavailable",
                "content",
                "application/problem+json"))
        .isNotEmpty();
  }

  @Test
  void givenReplayOperation_whenContractRead_thenOptionalBodyKeyAndStatusesMatchImplementation() {
    // Given
    var operation = at(spec, "paths", "/v1/deliveries/{deliveryId}/replay", "post");
    var schemas = at(spec, "components", "schemas");

    // When
    var responses = at(operation, "responses");
    var key =
        ((List<?>) operation.get("parameters"))
            .stream()
                .map(this::object)
                .filter(parameter -> "Idempotency-Key".equals(parameter.get("name")))
                .findFirst()
                .orElseThrow();

    // Then: the body is optional, its reason limit is the controller's, the key is required
    assertThat(at(operation, "requestBody").get("required")).isEqualTo(false);
    assertThat(at(schemas, "ReplayRequest", "properties", "reason").get("maxLength"))
        .isEqualTo(ReplayRequest.MAX_REASON_LENGTH);
    assertThat(at(schemas, "ReplayRequest").get("additionalProperties")).isEqualTo(false);
    assertThat(key.get("in")).isEqualTo("header");
    assertThat(key.get("required")).isEqualTo(true);
    assertThat(at(key, "schema").get("maxLength")).isEqualTo(128);
    assertThat(at(schemas, "ReplayResponse").get("required"))
        .isEqualTo(List.of("deliveryId", "cycleNumber", "replayed", "replayedAt"));
    // Then: 202 for a new cycle, 200 for a repeat, and 409 covers the disabled endpoint
    assertThat(responses.keySet().stream().map(Object::toString).toList())
        .contains("200", "202", "400", "401", "404", "409", "413", "415", "429", "500", "503");
    for (String status : List.of("200", "202")) {
      assertThat(at(responses, status, "content", "application/json", "schema").get("$ref"))
          .isEqualTo("#/components/schemas/ReplayResponse");
    }
    assertThat(at(responses, "409").get("description").toString()).contains("disabled");
  }

  // ==================== READ API TESTS (remediation step R7.1, ADR-023) ====================

  @Test
  void givenDeliverySchemas_whenComparingEnums_thenValuesMatchDomainEnums() {
    // Given
    var schemas = at(spec, "components", "schemas");
    List<String> statuses = Arrays.stream(DeliveryStatus.values()).map(Enum::name).toList();
    List<String> terminal =
        Arrays.stream(DeliveryStatus.values())
            .filter(DeliveryStatus::terminal)
            .map(Enum::name)
            .toList();
    List<String> outcomes = Arrays.stream(AttemptOutcome.values()).map(Enum::name).toList();

    // When
    Object deliveryStatus = at(schemas, "DeliveryStatus").get("enum");
    Object statusProperty = at(schemas, "Delivery", "properties", "status").get("$ref");
    Object statusFilter =
        at(spec, "components", "parameters", "deliveryStatus", "schema").get("$ref");
    Object terminalStatus =
        at(schemas, "DeliveryCycle", "properties", "terminalStatus").get("enum");
    Object outcome = at(schemas, "DeliveryAttempt", "properties", "outcome").get("enum");

    // Then: the same values in the same order; the delivery and the status filter share the schema
    assertThat(deliveryStatus).isEqualTo(statuses);
    assertThat(statusProperty).isEqualTo(DELIVERY_STATUS_SCHEMA);
    assertThat(statusFilter).isEqualTo(DELIVERY_STATUS_SCHEMA);
    assertThat(terminalStatus).isEqualTo(terminal);
    assertThat(outcome).isEqualTo(outcomes);
  }

  private static final String DELIVERY_STATUS_SCHEMA = "#/components/schemas/DeliveryStatus";

  /**
   * One line of DeliveryStatus's list of legal transitions: a state and the states it can reach.
   */
  private static final Pattern TRANSITION_LINE =
      Pattern.compile("- ([A-Z_]+): (none|[A-Z_]+(?:, [A-Z_]+)*)");

  @Test
  void givenDeliveryStatusSchema_whenReadingItsTransitions_thenEqualToCanTransitionTo() {
    // Given: the schema's list of legal transitions (step DD.2 of docs/DEVELOPER_DOCS_PLAN.md;
    // the documentation site draws the delivery lifecycle from it)
    String description =
        at(spec, "components", "schemas", "DeliveryStatus").get("description").toString();
    Map<String, Set<String>> documented = new TreeMap<>();
    for (String line : description.lines().toList()) {
      Matcher matcher = TRANSITION_LINE.matcher(line);
      if (!matcher.matches()) continue;
      Set<String> targets =
          "none".equals(matcher.group(2))
              ? Set.of()
              : new TreeSet<>(Arrays.asList(matcher.group(2).split(", ")));
      assertThat(documented.put(matcher.group(1), targets))
          .as("%s is listed once", matcher.group(1))
          .isNull();
    }

    // When: every transition the domain allows
    Map<String, Set<String>> domain = new TreeMap<>();
    for (DeliveryStatus from : DeliveryStatus.values()) {
      Set<String> targets = new TreeSet<>();
      for (DeliveryStatus to : DeliveryStatus.values()) {
        if (from.canTransitionTo(to)) targets.add(to.name());
      }
      domain.put(from.name(), targets);
    }

    // Then: one line per state, with exactly the states canTransitionTo accepts
    assertThat(documented).isEqualTo(domain);
  }

  @Test
  void givenLimitParameter_whenComparingMaximum_thenMatchesControllerConstant() {
    // Given
    var parameters = at(spec, "components", "parameters");

    // When
    var limit = at(parameters, "limit", "schema");
    var historyLimit = at(parameters, "historyLimit", "schema");

    // Then
    assertThat(DeliveryQueryService.MAX_LIMIT).isEqualTo(100);
    assertThat(limit.get("maximum")).isEqualTo(DeliveryQueryService.MAX_LIMIT);
    assertThat(limit.get("minimum")).isEqualTo(1);
    assertThat(limit.get("default")).isEqualTo(DeliveryQueryService.DEFAULT_DELIVERY_LIMIT);
    assertThat(historyLimit.get("maximum")).isEqualTo(DeliveryQueryService.MAX_LIMIT);
    assertThat(historyLimit.get("default")).isEqualTo(DeliveryQueryService.DEFAULT_HISTORY_LIMIT);
    assertThat(at(parameters, "historyLimit").get("name")).isEqualTo("limit");
    for (String list :
        List.of(
            "DeliveryListResponse", "DeliveryAttemptListResponse", "DeliveryCycleListResponse")) {
      var properties = at(spec, "components", "schemas", list, "properties");
      assertThat(at(properties, "limit").get("maximum")).isEqualTo(DeliveryQueryService.MAX_LIMIT);
    }
  }

  @Test
  void givenReadOperations_whenContractRead_thenStatusesPayloadAndExclusionsAreDocumented() {
    // Given: the six read operations and the statuses each one answers
    Map<String, List<String>> statuses =
        Map.of(
            "/v1/deliveries", List.of("200", "400", "401", "413", "429", "500", "503"),
            "/v1/deliveries/{deliveryId}",
                List.of("200", "400", "401", "404", "413", "429", "500", "503"),
            "/v1/deliveries/{deliveryId}/attempts",
                List.of("200", "400", "401", "404", "413", "429", "500", "503"),
            "/v1/deliveries/{deliveryId}/cycles",
                List.of("200", "400", "401", "404", "413", "429", "500", "503"),
            "/v1/events/{eventId}", List.of("200", "400", "401", "404", "413", "429", "500", "503"),
            "/v1/events/{eventId}/deliveries",
                List.of("200", "400", "401", "404", "413", "429", "500", "503"));
    var schemas = at(spec, "components", "schemas");

    // When / Then: each operation documents exactly those statuses
    statuses.forEach((path, expected) ->
        assertThat(
                at(spec, "paths", path, "get", "responses").keySet().stream()
                    .map(Object::toString)
                    .toList())
            .as(path)
            .containsExactlyInAnyOrderElementsOf(expected));
    // Then: every read 200 forbids caches to store it (CodeRabbit PR #35, M2): the response is
    // project-specific, its URL is not
    statuses
        .keySet()
        .forEach(path -> {
          var cacheControl = at(spec, "paths", path, "get", "responses", "200", "headers");
          assertThat(at(cacheControl, "Cache-Control").get("required")).as(path).isEqualTo(true);
          assertThat(at(cacheControl, "Cache-Control", "schema").get("const"))
              .as(path)
              .isEqualTo("no-store");
        });
    // Then: only the event carries data; deliveries carry destinationUrl but no lease, replay or
    // secret field
    assertThat(names(at(schemas, "Event", "properties"))).contains("data");
    for (String name :
        List.of(
            "Delivery",
            "DeliveryListResponse",
            "DeliveryAttempt",
            "DeliveryAttemptListResponse",
            "DeliveryCycle",
            "DeliveryCycleListResponse")) {
      assertThat(names(at(schemas, name, "properties")))
          .as(name)
          .doesNotContain(
              "data",
              "payload",
              "leaseOwner",
              "leaseToken",
              "leaseExpiresAt",
              "replayKey",
              "replayFingerprint",
              "actorApiKeyId",
              "signingSecret");
    }
    var destination = at(schemas, "Delivery", "properties", "destinationUrl");
    assertThat(destination.get("format")).isEqualTo("uri");
    assertThat(destination.get("description").toString()).contains("current cycle");
    assertThat(at(spec, "components", "parameters", "cursor").get("description").toString())
        .contains("Opaque");
    assertThat(at(spec, "info").get("description").toString())
        .contains("status=DEAD_LETTERED")
        .contains("nextCursor");
  }

  private static List<String> names(Map<?, ?> properties) {
    return properties.keySet().stream().map(Object::toString).toList();
  }

  // ==================== STATUS PROOF MAP (remediation step R7.2, audit L-04) ====================

  private static final String STATUS = "com.hookrelay.http.ApiStatusContractIntegrationTest#";
  private static final String SECURITY = "com.hookrelay.http.HttpSecurityIntegrationTest#";
  private static final String POOL = "com.hookrelay.http.PoolExhaustionHttpIntegrationTest#";
  private static final String FAULT = "com.hookrelay.http.UnexpectedFaultHttpIntegrationTest#";
  private static final String SIGNING = "com.hookrelay.http.SigningUnavailableHttpIntegrationTest#";
  private static final String MANAGEMENT = "com.hookrelay.http.ManagementExposureIntegrationTest#";
  private static final String INGEST = "com.hookrelay.event.api.EventIngestionHttpIntegrationTest#";
  private static final String READ = "com.hookrelay.delivery.api.DeliveryApiHttpIntegrationTest#";
  private static final String REPLAY =
      "com.hookrelay.delivery.api.DeliveryReplayHttpIntegrationTest#";
  private static final String DELETION =
      "com.hookrelay.endpoint.api.EndpointDeletionHttpIntegrationTest#";
  private static final String SUBSCRIPTION_CAP =
      "com.hookrelay.endpoint.api.EndpointSubscriptionCapIntegrationTest#";
  private static final String TRANSPORT =
      "com.hookrelay.delivery.transport.SsrfSafeWebhookTransportTlsIntegrationTest#";
  private static final String E2E = "com.hookrelay.delivery.EndToEndDeliveryIntegrationTest#";
  private static final String SCHEDULER = "com.hookrelay.delivery.application.RetrySchedulerTest#";
  private static final String CONSOLE =
      "com.hookrelay.auth.console.ConsoleAuthenticationHttpIntegrationTest#";
  private static final String CONSOLE_FAILURE =
      "com.hookrelay.auth.console.ConsoleFailureHttpIntegrationTest#";
  private static final String CONSOLE_TEXT_BODY =
      CONSOLE_FAILURE + "givenTextPlainBody_whenCallingConsoleOperationWithBody_then415Documented";
  private static final String CONSOLE_RATE_LIMIT =
      "com.hookrelay.auth.console.ConsoleRateLimitHttpIntegrationTest#";
  private static final String ORGANIZATIONS =
      "com.hookrelay.organization.api.OrganizationConsoleHttpIntegrationTest#";
  private static final String MEMBERS =
      "com.hookrelay.organization.api.MemberConsoleHttpIntegrationTest#";
  private static final String AUDIT_LOG =
      "com.hookrelay.organization.api.OrganizationAuditConsoleHttpIntegrationTest#";
  private static final String MATRIX =
      "com.hookrelay.organization.api.ConsolePermissionMatrixHttpIntegrationTest#";
  private static final String ACCOUNT_DELETION =
      "com.hookrelay.auth.user.AccountDeletionHttpIntegrationTest#";
  private static final String DEACTIVATION =
      "com.hookrelay.organization.api.OrganizationDeactivationHttpIntegrationTest#";
  private static final String OFFBOARDING_MATRIX =
      MATRIX + "givenOffboardingRoutes_whenCalledByEveryRole_thenMatrixHolds";
  private static final String CONSOLE_MATRIX =
      MATRIX
          + "givenConsoleRolesMatrix_whenEveryConsoleRouteCalledByEveryRole_thenStatusMatchesMatrix";
  private static final String CROSS_TENANT =
      MATRIX + "givenOtherOrganizationsIdsInEveryRoute_whenCalled_then404AndNoRowsChanged";
  private static final String MALFORMED_UUIDS =
      ORGANIZATIONS
          + "givenMalformedUuidPathVariable_whenCallingEveryOrganizationRoute_then400Documented";
  private static final String UNVERIFIED_EMAIL =
      ORGANIZATIONS + "givenUnverifiedEmail_whenCallingOrganizationRoutes_then403EmailNotVerified";
  private static final String INVITATIONS =
      "com.hookrelay.organization.api.InvitationConsoleHttpIntegrationTest#";
  private static final String INVITATION_MATRIX =
      MATRIX + "givenInvitationRoutes_whenCalledByEveryRole_thenMatrixHolds";
  private static final String INVITATIONS_UNVERIFIED_EMAIL =
      INVITATIONS + "givenUnverifiedEmail_whenCallingInvitationRoutes_then403EmailNotVerified";
  private static final String PROJECTS =
      "com.hookrelay.project.api.ProjectConsoleHttpIntegrationTest#";
  private static final String API_KEYS =
      "com.hookrelay.auth.apikey.api.ApiKeyConsoleHttpIntegrationTest#";
  private static final String PROJECT_MATRIX =
      MATRIX + "givenProjectAndApiKeyRoutes_whenCalledByEveryRole_thenMatrixHolds";
  private static final String PROJECT_CROSS_TENANT =
      MATRIX
          + "givenOtherOrganizationsProjectInEveryProjectRoute_whenCalled_then404AndNoRowsChanged";
  private static final String PROJECTS_UNVERIFIED_EMAIL =
      PROJECTS + "givenUnverifiedEmail_whenCallingProjectRoutes_then403EmailNotVerified";
  private static final String API_KEYS_UNVERIFIED_EMAIL =
      API_KEYS + "givenUnverifiedEmail_whenCallingApiKeyRoutes_then403EmailNotVerified";
  private static final String CONSOLE_ENDPOINTS =
      "com.hookrelay.endpoint.api.ConsoleEndpointHttpIntegrationTest#";
  private static final String CONSOLE_DELIVERIES =
      "com.hookrelay.delivery.api.ConsoleDeliveryHttpIntegrationTest#";
  private static final String CONSOLE_EVENTS =
      "com.hookrelay.event.api.ConsoleEventHttpIntegrationTest#";
  private static final String MIRROR_MATRIX =
      MATRIX + "givenMirroredProjectRoutes_whenCalledByEveryRole_thenMatrixHolds";
  private static final String MIRROR_CROSS_TENANT =
      CONSOLE_ENDPOINTS
          + "givenProjectOfOtherOrganization_whenAnyConsoleProjectRoute_then404AndNoRowsChanged";
  private static final String MIRROR_UNVERIFIED_EMAIL =
      CONSOLE_ENDPOINTS + "givenUnverifiedEmail_whenCallingMirroredRoutes_then403EmailNotVerified";
  private static final String MIRROR_MUTATIONS =
      CONSOLE_ENDPOINTS
          + "givenDeveloper_whenEveryEndpointMutationThroughConsole_thenOneAuditRowEachExceptNoOps";
  private static final String MIRROR_ENDPOINT_READS =
      CONSOLE_ENDPOINTS
          + "givenEndpointsAndSubscriptions_whenReadThroughConsoleAndMachineApi_thenSameBodies";
  private static final String MIRROR_INVALID_REPLAYS =
      CONSOLE_DELIVERIES
          + "givenInvalidReplayRequests_whenReplayedThroughConsole_thenSameProblemsAsMachineApi";

  /**
   * The console mirror of the replay: besides the console's own 429 (step A.8), it answers the
   * replay quota's 429, shared with machine replays (step A.6), as a problem alternative.
   */
  private static final String CONSOLE_REPLAY =
      "post /v1/console/projects/{projectId}/deliveries/{deliveryId}/replay";

  /**
   * Statuses that apply to every API-key operation, each proven by one HTTP test that calls every
   * such operation of the document ({@code OpenApiContract.operations(API_KEY)}).
   */
  private static final Map<String, String> EVERY_API_KEY_OPERATION_PROOFS =
      Map.of(
          "401",
          STATUS
              + "givenMissingApiKey_whenCallingAnyRoute_then401WithWwwAuthenticateAndCacheControlNoStore",
          "413",
          STATUS + "givenOversizedBody_whenCallingEveryOperation_then413Documented",
          "429",
          STATUS + "givenExhaustedProjectQuota_whenCallingEveryOperation_then429Documented",
          "500",
          FAULT
              + "givenUnexpectedDatabaseFault_whenCallingEveryOperation_then500GenericProblemDocumented",
          "503",
          POOL
              + "givenPoolExhausted_whenCallingEveryOperation_then503ServiceUnavailableDocumented");

  /**
   * Statuses that apply to every console operation (security scheme {@code consoleBearer}, step A.2
   * of {@code docs/AUTH_PLAN.md}), each proven by one HTTP test that calls every console operation
   * with a valid token, or without one for the 401. Console operations are never charged by the
   * project quota; their 429 is the console's own request window (step A.8), proven on every
   * console operation and on no machine operation.
   */
  private static final Map<String, String> EVERY_CONSOLE_OPERATION_PROOFS =
      Map.of(
          "401",
          CONSOLE
              + "givenNoAuthorizationHeader_whenCallingEveryConsoleRoute_then401ConsoleProblemDocumented",
          "413",
          CONSOLE_FAILURE + "givenOversizedBody_whenCallingEveryConsoleRoute_then413Documented",
          "429",
          CONSOLE_RATE_LIMIT + "givenEveryConsoleOperation_whenQuotaExhausted_then429Documented",
          "500",
          CONSOLE_FAILURE + "givenUnexpectedFailure_whenCallingEveryConsoleRoute_then500Documented",
          "503",
          CONSOLE_FAILURE
              + "givenDatabaseUnavailable_whenCallingEveryConsoleRoute_then503Documented");

  /** The every-operation proofs of an operation's security scheme. */
  private static Map<String, String> everyOperationProofs(Operation operation) {
    return switch (operation.scheme()) {
      case API_KEY -> EVERY_API_KEY_OPERATION_PROOFS;
      case CONSOLE_BEARER -> EVERY_CONSOLE_OPERATION_PROOFS;
      case NONE -> Map.of();
    };
  }

  /** The 400 of every operation with a UUID path parameter, proven on each of them. */
  private static final String UUID_ROUTE_PROOF =
      STATUS
          + "givenMalformedUuidPathVariable_whenCallingEveryIdRoute_then400ProblemDetailDocumented";

  /** Operation-specific proofs: {@code "<method> <path> <status>"} to proving test methods. */
  private static final Map<String, List<String>> PROOFS =
      Map.ofEntries(
          Map.entry(
              "post /v1/events 400",
              List.of(
                  STATUS + "givenInvalidIdempotencyKey_whenIngesting_then400Documented",
                  STATUS + "givenIdempotencyKeyLongerThan128_whenIngesting_then400Documented",
                  INGEST
                      + "givenNumberBeyondDeliverableDigits_whenPostedOverHttp_thenReturns400Problem")),
          Map.entry(
              "post /v1/events 409",
              List.of(
                  INGEST + "givenSameValueDifferentFloatSpelling_whenRetriedOverHttp_thenConflict",
                  STATUS
                      + "givenProblemComponentExamples_whenReproducedOverHttp_thenBodiesMatchDocumentedExamples")),
          Map.entry(
              "post /v1/events 413",
              List.of(
                  SECURITY + "returns413ForKnownAndUnknownLengthBodiesOnEveryWriteApi",
                  SECURITY
                      + "givenOversizedEventDataWithinBodyCap_whenPost_thenReturns413ProblemMentioningEventData",
                  INGEST
                      + "givenExpandingNumericLiterals_whenPostedOverHttp_thenReturns413ProblemAndNothingPersisted",
                  INGEST
                      + "givenNumbersRenderedBeyondOneMebibyte_whenPostedOverHttp_thenReturns413ProblemAndNothingPersisted")),
          Map.entry(
              "post /v1/events 415",
              List.of(
                  SECURITY
                      + "givenUnsupportedMediaType_whenPostWithKey_thenReturns415ProblemDetail",
                  STATUS + "givenUnsupportedContentType_whenSendingABody_then415Documented")),
          Map.entry(
              "get /v1/events/{eventId} 404",
              List.of(
                  READ
                      + "givenForeignApiKey_whenReadingEveryDeliveryAndEventRoute_then404ProblemDetail",
                  READ + "givenForeignEvent_whenGetEventOrEventDeliveries_then404")),
          Map.entry(
              "get /v1/events/{eventId}/deliveries 400",
              List.of(READ + "givenNonUuidPathId_whenReading_then400NamingTheParameter")),
          Map.entry(
              "get /v1/events/{eventId}/deliveries 404",
              List.of(
                  READ
                      + "givenForeignApiKey_whenReadingEveryDeliveryAndEventRoute_then404ProblemDetail",
                  READ + "givenForeignEvent_whenGetEventOrEventDeliveries_then404")),
          Map.entry(
              "get /v1/endpoints 400",
              List.of(
                  STATUS + "givenInvalidPagination_whenListingEndpoints_then400Documented",
                  SECURITY + "givenInvalidPagination_whenListWithKey_thenReturns400ProblemDetail")),
          Map.entry(
              "post /v1/endpoints 400",
              List.of(SECURITY + "validJsonReportsFieldLengthValidation")),
          Map.entry(
              "post /v1/endpoints 409",
              List.of(
                  STATUS + "givenDuplicateUrl_whenCreatingOrUpdatingEndpoint_then409Documented")),
          Map.entry(
              "post /v1/endpoints 415",
              List.of(STATUS + "givenUnsupportedContentType_whenSendingABody_then415Documented")),
          Map.entry(
              "post /v1/endpoints 503",
              List.of(
                  SIGNING
                      + "givenNoSigningKey_whenCreatingEndpoint_then503SigningUnavailableAndNothingWritten")),
          Map.entry(
              "get /v1/endpoints/{endpointId} 404",
              List.of(SECURITY + "isolatesAnExistingEndpointAcrossEveryOperation")),
          Map.entry(
              "patch /v1/endpoints/{endpointId} 404",
              List.of(SECURITY + "isolatesAnExistingEndpointAcrossEveryOperation")),
          Map.entry(
              "patch /v1/endpoints/{endpointId} 409",
              List.of(
                  STATUS + "givenDuplicateUrl_whenCreatingOrUpdatingEndpoint_then409Documented")),
          Map.entry(
              "patch /v1/endpoints/{endpointId} 413",
              List.of(SECURITY + "returns413ForKnownAndUnknownLengthBodiesOnEveryWriteApi")),
          Map.entry(
              "patch /v1/endpoints/{endpointId} 415",
              List.of(STATUS + "givenUnsupportedContentType_whenSendingABody_then415Documented")),
          Map.entry(
              "delete /v1/endpoints/{endpointId} 404",
              List.of(
                  SECURITY + "isolatesAnExistingEndpointAcrossEveryOperation",
                  DELETION
                      + "givenQueuedDelivery_whenDeleteOverHttp_then204AndDeliveryCancelledWithEndpointDeleted")),
          Map.entry(
              "delete /v1/endpoints/{endpointId} 503",
              List.of(
                  DELETION
                      + "givenLockTimeoutWaitingForControlRow_whenDeleteOverHttp_then503WithRetryAfterAndNoInternals")),
          Map.entry(
              "post /v1/endpoints/{endpointId}/enable 404",
              List.of(SECURITY + "isolatesAnExistingEndpointAcrossEveryOperation")),
          Map.entry(
              "post /v1/endpoints/{endpointId}/disable 404",
              List.of(SECURITY + "isolatesAnExistingEndpointAcrossEveryOperation")),
          Map.entry(
              "post /v1/endpoints/{endpointId}/rotate-secret 404",
              List.of(SECURITY + "isolatesAnExistingEndpointAcrossEveryOperation")),
          Map.entry(
              "post /v1/endpoints/{endpointId}/rotate-secret 503",
              List.of(SIGNING + "givenNoSigningKey_whenRotatingSecret_then503SigningUnavailable")),
          Map.entry(
              "put /v1/endpoints/{endpointId}/subscriptions/{eventType} 400",
              List.of(
                  STATUS + "givenInvalidEventType_whenPutOrDeleteSubscription_then400Documented",
                  STATUS + "givenOverlongEventType_whenPutOrDeleteSubscription_then400Documented",
                  SECURITY
                      + "givenInvalidEventType_whenSubscribeWithKey_thenReturns400ProblemDetail")),
          Map.entry(
              "put /v1/endpoints/{endpointId}/subscriptions/{eventType} 404",
              List.of(SECURITY + "isolatesAnExistingEndpointAcrossEveryOperation")),
          Map.entry(
              "put /v1/endpoints/{endpointId}/subscriptions/{eventType} 409",
              List.of(
                  SUBSCRIPTION_CAP
                      + "givenEndpointAtSubscriptionCap_whenSubscribe_then409AndNoRowInserted",
                  SUBSCRIPTION_CAP
                      + "givenConcurrentSubscribesAtCapMinusOne_whenRace_thenExactlyOneSucceeds")),
          Map.entry(
              "delete /v1/endpoints/{endpointId}/subscriptions/{eventType} 400",
              List.of(
                  STATUS + "givenInvalidEventType_whenPutOrDeleteSubscription_then400Documented",
                  STATUS + "givenOverlongEventType_whenPutOrDeleteSubscription_then400Documented")),
          Map.entry(
              "delete /v1/endpoints/{endpointId}/subscriptions/{eventType} 404",
              List.of(SECURITY + "isolatesAnExistingEndpointAcrossEveryOperation")),
          Map.entry(
              "get /v1/endpoints/{endpointId}/subscriptions 400",
              List.of(
                  SECURITY
                      + "givenNonUuidEndpointId_whenRequestWithKey_thenReturns400ProblemDetail")),
          Map.entry(
              "get /v1/endpoints/{endpointId}/subscriptions 404",
              List.of(SECURITY + "isolatesAnExistingEndpointAcrossEveryOperation")),
          Map.entry(
              "post /v1/deliveries/{deliveryId}/replay 400",
              List.of(
                  REPLAY + "givenMissingHeader_whenPostReplay_then400",
                  REPLAY + "givenInvalidKeyCharacters_whenPostReplay_then400ProblemJson",
                  REPLAY + "givenKeyLongerThan128_whenPostReplay_then400",
                  REPLAY + "givenMalformedJsonBody_whenPostReplay_then400",
                  REPLAY + "givenInvalidReasonOrBodyShape_whenPostReplay_then400ProblemJson",
                  REPLAY + "givenReasonLongerThan160Chars_whenPostReplay_then400ProblemJson")),
          Map.entry(
              "post /v1/deliveries/{deliveryId}/replay 404",
              List.of(
                  REPLAY + "givenUnknownDelivery_whenPostReplay_then404",
                  REPLAY + "givenOtherProjectsDelivery_whenPostReplay_then404AndNothingWritten")),
          Map.entry(
              "post /v1/deliveries/{deliveryId}/replay 409",
              List.of(
                  REPLAY
                      + "givenSameKeyDifferentReason_whenPostReplayTwice_then409ProblemJsonAndNoNewCycle",
                  REPLAY + "givenDisabledEndpoint_whenPostReplay_then409",
                  REPLAY + "givenNotDeadLettered_whenPostReplay_then409")),
          Map.entry(
              "post /v1/deliveries/{deliveryId}/replay 415",
              List.of(
                  REPLAY + "givenTextPlainBody_whenPostReplay_then415",
                  STATUS + "givenUnsupportedContentType_whenSendingABody_then415Documented")),
          Map.entry(
              "post /v1/deliveries/{deliveryId}/replay 429",
              List.of(REPLAY + "givenQuotaExceeded_whenPostReplay_then429WithRetryAfterHeader")),
          Map.entry(
              "post /v1/deliveries/{deliveryId}/replay 503",
              List.of(
                  SIGNING
                      + "givenNoSigningKey_whenReplayingDeadLetter_then503SigningUnavailableAndNoCycle")),
          Map.entry(
              "get /v1/deliveries 400",
              List.of(
                  READ
                      + "givenInvalidStatusLimitCursorOrInstantRange_whenListing_then400ProblemDetail",
                  READ
                      + "givenCursorFromAnotherProjectFilterOrResource_whenListing_then400InvalidCursor")),
          Map.entry(
              "get /v1/deliveries/{deliveryId} 404",
              List.of(
                  READ
                      + "givenForeignApiKey_whenReadingEveryDeliveryAndEventRoute_then404ProblemDetail",
                  READ + "givenUnknownDelivery_whenGetAttempts_then404NotEmptyList")),
          Map.entry(
              "get /v1/deliveries/{deliveryId}/attempts 400",
              List.of(
                  READ
                      + "givenInvalidLimitOrCursor_whenListingAttemptsOrCycles_then400ProblemDetail")),
          Map.entry(
              "get /v1/deliveries/{deliveryId}/attempts 404",
              List.of(
                  READ
                      + "givenForeignApiKey_whenReadingEveryDeliveryAndEventRoute_then404ProblemDetail",
                  READ + "givenUnknownDelivery_whenGetAttempts_then404NotEmptyList")),
          Map.entry(
              "get /v1/deliveries/{deliveryId}/cycles 400",
              List.of(
                  READ
                      + "givenInvalidLimitOrCursor_whenListingAttemptsOrCycles_then400ProblemDetail")),
          Map.entry(
              "get /v1/deliveries/{deliveryId}/cycles 404",
              List.of(
                  READ
                      + "givenForeignApiKey_whenReadingEveryDeliveryAndEventRoute_then404ProblemDetail",
                  READ + "givenUnknownDelivery_whenGetAttempts_then404NotEmptyList")),
          Map.entry(
              "get /v1/console/me 400",
              List.of(
                  CONSOLE
                      + "givenHeaderValueWithControlCharacter_whenRequested_then400ProblemBody")),
          Map.entry(
              "get /v1/console/me 401",
              List.of(
                  CONSOLE + "givenExpiredToken_whenGetMe_then401ConsoleProblem",
                  CONSOLE + "givenTokenNotYetValid_whenGetMe_then401ConsoleProblem",
                  CONSOLE + "givenTokenFromOtherIssuer_whenGetMe_then401ConsoleProblem",
                  CONSOLE + "givenTokenWithoutApiAudience_whenGetMe_then401ConsoleProblem",
                  CONSOLE + "givenTokenOfOtherClient_whenGetMe_then401ConsoleProblem",
                  CONSOLE + "givenIdToken_whenGetMe_then401ConsoleProblem",
                  CONSOLE + "givenUnsignedToken_whenGetMe_then401ConsoleProblem",
                  CONSOLE + "givenHs256TokenKeyedWithPublicKey_whenGetMe_then401ConsoleProblem",
                  CONSOLE + "givenOtherRejectedToken_whenGetMe_then401ConsoleProblem",
                  CONSOLE + "givenMalformedBearerHeader_whenGetMe_then401ConsoleProblem",
                  CONSOLE + "givenWrongScheme_whenGetMe_then401ConsoleProblemWithoutError",
                  CONSOLE + "givenApiKeyWithoutToken_whenGetMe_then401ConsoleProblem",
                  CONSOLE + "givenDeletionPendingUser_whenGetMe_then401ConsoleProblem",
                  CONSOLE
                      + "givenUnknownKidFlood_whenRequested_thenAtMostTwoJwksFetchesPerRefetchInterval",
                  CONSOLE + "givenJwksUnreachableAndUnknownKid_whenGetMe_then401NotServerError")),
          Map.entry(
              "delete /v1/console/me 400",
              List.of(ACCOUNT_DELETION + "givenMissingConfirmationHeader_whenDeleteMe_then400")),
          Map.entry(
              "delete /v1/console/me 409",
              List.of(
                  ACCOUNT_DELETION
                      + "givenSoleOwnerOfActiveOrganization_whenDeleteMe_then409LastOwnerWithOrganizationIds")),
          Map.entry(
              "post /v1/console/organizations/{organizationId}/deactivate 400",
              List.of(
                  DEACTIVATION + "givenWrongConfirmName_whenDeactivate_then400AndNothingChanged",
                  MALFORMED_UUIDS)),
          Map.entry(
              "post /v1/console/organizations/{organizationId}/deactivate 403",
              List.of(DEACTIVATION + "givenAdmin_whenDeactivate_then403", OFFBOARDING_MATRIX)),
          Map.entry(
              "post /v1/console/organizations/{organizationId}/deactivate 404",
              List.of(
                  DEACTIVATION + "givenDeactivatedOrganization_whenAnyConsoleRoute_then404",
                  CROSS_TENANT)),
          Map.entry(
              "post /v1/console/organizations/{organizationId}/deactivate 415",
              List.of(
                  DEACTIVATION
                      + "givenUnsupportedContentType_whenDeactivate_then415ConsoleUnsupportedMediaType")),
          Map.entry("get /v1/console/organizations 403", List.of(UNVERIFIED_EMAIL)),
          Map.entry(
              "get /v1/console/organizations 400",
              List.of(
                  CONSOLE
                      + "givenHeaderValueWithControlCharacter_whenRequested_then400ProblemBody")),
          Map.entry("post /v1/console/organizations 415", List.of(CONSOLE_TEXT_BODY)),
          Map.entry(
              "patch /v1/console/organizations/{organizationId} 415", List.of(CONSOLE_TEXT_BODY)),
          Map.entry(
              "patch /v1/console/organizations/{organizationId}/members/{userId} 415",
              List.of(CONSOLE_TEXT_BODY)),
          Map.entry(
              "post /v1/console/organizations/{organizationId}/invitations 415",
              List.of(CONSOLE_TEXT_BODY)),
          Map.entry("post /v1/console/invitations/accept 415", List.of(CONSOLE_TEXT_BODY)),
          Map.entry(
              "post /v1/console/organizations/{organizationId}/projects 415",
              List.of(CONSOLE_TEXT_BODY)),
          Map.entry("patch /v1/console/projects/{projectId} 415", List.of(CONSOLE_TEXT_BODY)),
          Map.entry(
              "post /v1/console/projects/{projectId}/api-keys 415", List.of(CONSOLE_TEXT_BODY)),
          Map.entry(
              "post /v1/console/organizations 400",
              List.of(
                  ORGANIZATIONS
                      + "givenInvalidName_whenCreateOrRenameOrganization_then400AndNothingWritten")),
          Map.entry(
              "post /v1/console/organizations 403",
              List.of(
                  ORGANIZATIONS
                      + "givenUnverifiedEmail_whenCreateOrganization_then403EmailNotVerified")),
          Map.entry(
              "post /v1/console/organizations 409",
              List.of(
                  ORGANIZATIONS
                      + "givenOwnerAtLimit_whenCreateOrganization_then409OrganizationLimitReached",
                  ORGANIZATIONS
                      + "givenMembershipLimitReached_whenCreateOrganization_then409MembershipLimitReached")),
          Map.entry(
              "get /v1/console/organizations/{organizationId} 400",
              List.of(
                  ORGANIZATIONS + "givenMalformedUuid_whenGetOrganization_then400",
                  MALFORMED_UUIDS)),
          Map.entry(
              "get /v1/console/organizations/{organizationId} 403", List.of(UNVERIFIED_EMAIL)),
          Map.entry(
              "get /v1/console/organizations/{organizationId} 404",
              List.of(
                  ORGANIZATIONS + "givenNonMember_whenGetOrganization_then404",
                  ORGANIZATIONS + "givenDeactivatedOrganization_whenGetOrganization_then404",
                  CROSS_TENANT)),
          Map.entry(
              "patch /v1/console/organizations/{organizationId} 400",
              List.of(
                  ORGANIZATIONS
                      + "givenInvalidName_whenCreateOrRenameOrganization_then400AndNothingWritten",
                  MALFORMED_UUIDS)),
          Map.entry(
              "patch /v1/console/organizations/{organizationId} 403",
              List.of(
                  ORGANIZATIONS + "givenViewer_whenRenameOrganization_then403InsufficientRole",
                  CONSOLE_MATRIX)),
          Map.entry(
              "patch /v1/console/organizations/{organizationId} 404",
              List.of(
                  ORGANIZATIONS
                      + "givenOrganizationDeactivatedAfterAuthorization_whenRenameOrganization_then404AndNothingChanged",
                  CROSS_TENANT)),
          Map.entry(
              "get /v1/console/organizations/{organizationId}/members 400",
              List.of(
                  MEMBERS + "givenCursorOfOtherOrganization_whenUsed_then400InvalidCursor",
                  MALFORMED_UUIDS)),
          Map.entry(
              "get /v1/console/organizations/{organizationId}/members 403",
              List.of(UNVERIFIED_EMAIL)),
          Map.entry(
              "get /v1/console/organizations/{organizationId}/members 404", List.of(CROSS_TENANT)),
          Map.entry(
              "patch /v1/console/organizations/{organizationId}/members/{userId} 400",
              List.of(MEMBERS + "givenInvalidRole_whenChangeRole_then400", MALFORMED_UUIDS)),
          Map.entry(
              "patch /v1/console/organizations/{organizationId}/members/{userId} 403",
              List.of(
                  MEMBERS + "givenAdmin_whenPromoteDeveloperToOwner_then403",
                  MEMBERS + "givenAdmin_whenChangeAdminToViewer_then403",
                  MEMBERS + "givenDeveloper_whenPromoteSelfToAdmin_then403",
                  CONSOLE_MATRIX)),
          Map.entry(
              "patch /v1/console/organizations/{organizationId}/members/{userId} 404",
              List.of(
                  MEMBERS + "givenUnknownMember_whenChangeOrRemove_then404MemberNotFound",
                  CROSS_TENANT)),
          Map.entry(
              "patch /v1/console/organizations/{organizationId}/members/{userId} 409",
              List.of(MEMBERS + "givenSoleOwner_whenDemoteSelf_then409LastOwner")),
          Map.entry(
              "delete /v1/console/organizations/{organizationId}/members/{userId} 400",
              List.of(MALFORMED_UUIDS)),
          Map.entry(
              "delete /v1/console/organizations/{organizationId}/members/{userId} 403",
              List.of(
                  MEMBERS + "givenDeveloper_whenRemoveOtherMember_then403InsufficientRole",
                  CONSOLE_MATRIX)),
          Map.entry(
              "delete /v1/console/organizations/{organizationId}/members/{userId} 404",
              List.of(
                  MEMBERS + "givenUnknownMember_whenChangeOrRemove_then404MemberNotFound",
                  CROSS_TENANT)),
          Map.entry(
              "delete /v1/console/organizations/{organizationId}/members/{userId} 409",
              List.of(MEMBERS + "givenSoleOwner_whenLeave_then409LastOwner")),
          Map.entry(
              "get /v1/console/organizations/{organizationId}/audit-events 400",
              List.of(
                  AUDIT_LOG + "givenCursorOfOtherProjectFilterOrInvalidQuery_whenReadAudit_then400",
                  MALFORMED_UUIDS)),
          Map.entry(
              "get /v1/console/organizations/{organizationId}/audit-events 403",
              List.of(AUDIT_LOG + "givenDeveloper_whenReadAudit_then403", CONSOLE_MATRIX)),
          Map.entry(
              "get /v1/console/organizations/{organizationId}/audit-events 404",
              List.of(CROSS_TENANT)),
          Map.entry(
              "post /v1/console/organizations/{organizationId}/invitations 400",
              List.of(
                  INVITATIONS + "givenInvalidEmailOrRole_whenInvited_then400AndNothingWritten",
                  MALFORMED_UUIDS)),
          Map.entry(
              "post /v1/console/organizations/{organizationId}/invitations 403",
              List.of(
                  INVITATIONS + "givenAdmin_whenInviteOwner_then403InsufficientRole",
                  INVITATIONS
                      + "givenAdminAndOpenOwnerOrAdminInvitation_whenReinvitedAsViewer_then403AndOldInvitationUnchanged",
                  INVITATIONS
                      + "givenFiftyPendingAndPrivilegedInvitation_whenAdminReplaces_then403AndUnchanged",
                  INVITATIONS_UNVERIFIED_EMAIL,
                  INVITATION_MATRIX)),
          Map.entry(
              "post /v1/console/organizations/{organizationId}/invitations 404",
              List.of(CROSS_TENANT)),
          Map.entry(
              "post /v1/console/organizations/{organizationId}/invitations 409",
              List.of(
                  INVITATIONS + "givenExistingMember_whenInvited_then409AlreadyMember",
                  INVITATIONS + "givenFiftyOpenInvitations_whenAnotherCreated_then409",
                  INVITATIONS
                      + "givenFiftyPendingAndExpiredInvitation_whenReplaced_then409AndOldRowUnchanged",
                  INVITATIONS
                      + "givenVerifiedDeletionPendingUser_whenInvited_then409InvitationAddressUnavailableAndNoInvitation",
                  INVITATIONS
                      + "givenConcurrentInviteCreationDuringDeletionPending_whenSerializedOnAddressLock_thenWaitsAndRejects409")),
          Map.entry(
              "get /v1/console/organizations/{organizationId}/invitations 400",
              List.of(
                  INVITATIONS + "givenCursorOfOtherOrganization_whenListed_then400InvalidCursor",
                  MALFORMED_UUIDS)),
          Map.entry(
              "get /v1/console/organizations/{organizationId}/invitations 403",
              List.of(INVITATIONS_UNVERIFIED_EMAIL, INVITATION_MATRIX)),
          Map.entry(
              "get /v1/console/organizations/{organizationId}/invitations 404",
              List.of(CROSS_TENANT)),
          Map.entry(
              "delete /v1/console/organizations/{organizationId}/invitations/{invitationId} 400",
              List.of(MALFORMED_UUIDS)),
          Map.entry(
              "delete /v1/console/organizations/{organizationId}/invitations/{invitationId} 403",
              List.of(
                  INVITATIONS + "givenAdminAndOwnerInvitation_whenRevoked_then403AndUnchanged",
                  INVITATIONS_UNVERIFIED_EMAIL,
                  INVITATION_MATRIX)),
          Map.entry(
              "delete /v1/console/organizations/{organizationId}/invitations/{invitationId} 404",
              List.of(
                  INVITATIONS + "givenInvitationOfOtherOrganization_whenRevoked_then404",
                  INVITATIONS + "givenOwner_whenRevokeInvitation_then204AndAuditRow",
                  CROSS_TENANT)),
          Map.entry(
              "post /v1/console/invitations/accept 400",
              List.of(INVITATIONS + "givenMalformedToken_whenAccepted_then400AndNothingChanged")),
          Map.entry(
              "post /v1/console/invitations/accept 401",
              List.of(
                  INVITATIONS
                      + "givenInactiveUserAlreadyAuthenticated_whenAcceptInvited_then401AndNoMembership")),
          Map.entry(
              "post /v1/console/invitations/accept 403",
              List.of(
                  INVITATIONS
                      + "givenDifferentVerifiedEmail_whenAccepted_then403EmailMismatchAndInvitationStaysOpen",
                  INVITATIONS + "givenUnverifiedEmail_whenAccepted_then403EmailNotVerified")),
          Map.entry(
              "post /v1/console/invitations/accept 404",
              List.of(
                  INVITATIONS + "givenExpiredInvitation_whenAccepted_then404InvitationInvalid",
                  INVITATIONS + "givenRevokedInvitation_whenAccepted_then404InvitationInvalid",
                  INVITATIONS
                      + "givenAcceptedInvitation_whenAcceptedByOtherUser_then404InvitationInvalid",
                  INVITATIONS + "givenDeactivatedOrganization_whenAccepted_then404",
                  INVITATIONS
                      + "givenEveryInvalidState_whenAccepted_thenIdentical404ApartFromTimestamp")),
          Map.entry(
              "post /v1/console/invitations/accept 409",
              List.of(
                  INVITATIONS + "givenMemberWithInvitation_whenAccepted_then409AlreadyMember",
                  INVITATIONS
                      + "givenMembershipLimitReached_whenAccepted_then409MembershipLimitReached")),
          Map.entry(
              "get /v1/console/organizations/{organizationId}/projects 400",
              List.of(MALFORMED_UUIDS)),
          Map.entry(
              "get /v1/console/organizations/{organizationId}/projects 403",
              List.of(PROJECTS_UNVERIFIED_EMAIL)),
          Map.entry(
              "get /v1/console/organizations/{organizationId}/projects 404", List.of(CROSS_TENANT)),
          Map.entry(
              "post /v1/console/organizations/{organizationId}/projects 400",
              List.of(
                  PROJECTS
                      + "givenInvalidNameOrEnvironment_whenCreateProject_then400AndNothingWritten",
                  PROJECTS + "givenNameOf121Characters_whenCreateOrRenameProject_then400",
                  MALFORMED_UUIDS)),
          Map.entry(
              "post /v1/console/organizations/{organizationId}/projects 403",
              List.of(
                  PROJECTS + "givenDeveloperOrViewer_whenCreateProject_then403InsufficientRole",
                  PROJECT_MATRIX)),
          Map.entry(
              "post /v1/console/organizations/{organizationId}/projects 404",
              List.of(
                  PROJECTS
                      + "givenOrganizationDeactivatedAfterAuthorization_whenCreateProject_then404AndNothingWritten",
                  CROSS_TENANT)),
          Map.entry(
              "post /v1/console/organizations/{organizationId}/projects 409",
              List.of(
                  PROJECTS + "givenDuplicateNameAndEnvironment_whenCreateProject_then409",
                  PROJECTS
                      + "givenOrganizationAtProjectLimit_whenCreateProject_then409ProjectLimitReached")),
          Map.entry("get /v1/console/projects/{projectId} 400", List.of(MALFORMED_UUIDS)),
          Map.entry("get /v1/console/projects/{projectId} 403", List.of(PROJECTS_UNVERIFIED_EMAIL)),
          Map.entry(
              "get /v1/console/projects/{projectId} 404",
              List.of(
                  PROJECTS + "givenProjectOfOtherOrganization_whenGetProject_then404",
                  PROJECTS + "givenProjectOfDeactivatedOrganization_whenGetProject_then404",
                  PROJECT_CROSS_TENANT)),
          Map.entry(
              "patch /v1/console/projects/{projectId} 400",
              List.of(
                  PROJECTS + "givenNameOf121Characters_whenCreateOrRenameProject_then400",
                  MALFORMED_UUIDS)),
          Map.entry(
              "patch /v1/console/projects/{projectId} 403",
              List.of(
                  PROJECTS + "givenDeveloperOrViewer_whenRenameProject_then403AndUnchanged",
                  PROJECT_MATRIX)),
          Map.entry(
              "patch /v1/console/projects/{projectId} 404",
              List.of(
                  PROJECTS
                      + "givenOrganizationDeactivatedAfterAuthorization_whenRenameProject_then404AndUnchanged",
                  PROJECT_CROSS_TENANT)),
          Map.entry(
              "patch /v1/console/projects/{projectId} 409",
              List.of(
                  PROJECTS + "givenNameTakenInEnvironment_whenRenameProject_then409AndUnchanged")),
          Map.entry(
              "get /v1/console/projects/{projectId}/api-keys 400",
              List.of(
                  API_KEYS + "givenCursorOfOtherProjectOrFilter_whenListed_then400InvalidCursor",
                  MALFORMED_UUIDS)),
          Map.entry(
              "get /v1/console/projects/{projectId}/api-keys 403",
              List.of(API_KEYS_UNVERIFIED_EMAIL)),
          Map.entry(
              "get /v1/console/projects/{projectId}/api-keys 404", List.of(PROJECT_CROSS_TENANT)),
          Map.entry(
              "post /v1/console/projects/{projectId}/api-keys 400",
              List.of(
                  API_KEYS + "givenInvalidName_whenCreateApiKey_then400AndNothingWritten",
                  API_KEYS + "givenNameOf81Characters_whenCreateApiKey_then400ButEightyAccepted",
                  MALFORMED_UUIDS)),
          Map.entry(
              "post /v1/console/projects/{projectId}/api-keys 403",
              List.of(API_KEYS + "givenViewer_whenCreateApiKey_then403", PROJECT_MATRIX)),
          Map.entry(
              "post /v1/console/projects/{projectId}/api-keys 404",
              List.of(
                  API_KEYS
                      + "givenOrganizationDeactivatedAfterAuthorization_whenCreateApiKey_then404AndNoKey",
                  PROJECT_CROSS_TENANT)),
          Map.entry(
              "post /v1/console/projects/{projectId}/api-keys 409",
              List.of(
                  API_KEYS + "givenTwentyActiveKeys_whenAnotherCreated_then409ApiKeyLimitReached")),
          Map.entry(
              "delete /v1/console/projects/{projectId}/api-keys/{apiKeyId} 400",
              List.of(MALFORMED_UUIDS)),
          Map.entry(
              "delete /v1/console/projects/{projectId}/api-keys/{apiKeyId} 403",
              List.of(
                  API_KEYS + "givenViewer_whenRevokeApiKey_then403AndKeyActive", PROJECT_MATRIX)),
          Map.entry(
              "delete /v1/console/projects/{projectId}/api-keys/{apiKeyId} 404",
              List.of(
                  API_KEYS + "givenKeyOfOtherProject_whenRevoked_then404AndKeyStillActive",
                  PROJECT_CROSS_TENANT)),
          Map.entry("get /v1/console/projects/{projectId}/endpoints 400", List.of(MALFORMED_UUIDS)),
          Map.entry(
              "get /v1/console/projects/{projectId}/endpoints 403",
              List.of(MIRROR_UNVERIFIED_EMAIL)),
          Map.entry(
              "get /v1/console/projects/{projectId}/endpoints 404",
              List.of(MIRROR_CROSS_TENANT, PROJECT_CROSS_TENANT)),
          Map.entry(
              "get /v1/console/projects/{projectId}/endpoints/{endpointId} 400",
              List.of(MALFORMED_UUIDS)),
          Map.entry(
              "get /v1/console/projects/{projectId}/endpoints/{endpointId} 403",
              List.of(MIRROR_UNVERIFIED_EMAIL)),
          Map.entry(
              "get /v1/console/projects/{projectId}/endpoints/{endpointId} 404",
              List.of(
                  CONSOLE_ENDPOINTS
                      + "givenEndpointOfOtherProject_whenFetchedUnderAuthorizedProject_then404",
                  MIRROR_CROSS_TENANT,
                  PROJECT_CROSS_TENANT)),
          Map.entry(
              "get /v1/console/projects/{projectId}/endpoints/{endpointId}/subscriptions 400",
              List.of(MALFORMED_UUIDS)),
          Map.entry(
              "get /v1/console/projects/{projectId}/endpoints/{endpointId}/subscriptions 403",
              List.of(MIRROR_UNVERIFIED_EMAIL)),
          Map.entry(
              "get /v1/console/projects/{projectId}/endpoints/{endpointId}/subscriptions 404",
              List.of(MIRROR_CROSS_TENANT, PROJECT_CROSS_TENANT)),
          Map.entry(
              "get /v1/console/projects/{projectId}/events/{eventId} 400",
              List.of(MALFORMED_UUIDS)),
          Map.entry(
              "get /v1/console/projects/{projectId}/events/{eventId} 403",
              List.of(MIRROR_UNVERIFIED_EMAIL)),
          Map.entry(
              "get /v1/console/projects/{projectId}/events/{eventId} 404",
              List.of(
                  CONSOLE_EVENTS
                      + "givenEventOfOtherProject_whenReadUnderAuthorizedProject_then404SameProblemAsMachineApi",
                  MIRROR_CROSS_TENANT,
                  PROJECT_CROSS_TENANT)),
          Map.entry(
              "get /v1/console/projects/{projectId}/events/{eventId}/deliveries 400",
              List.of(MALFORMED_UUIDS)),
          Map.entry(
              "get /v1/console/projects/{projectId}/events/{eventId}/deliveries 403",
              List.of(MIRROR_UNVERIFIED_EMAIL)),
          Map.entry(
              "get /v1/console/projects/{projectId}/events/{eventId}/deliveries 404",
              List.of(MIRROR_CROSS_TENANT, PROJECT_CROSS_TENANT)),
          Map.entry(
              "get /v1/console/projects/{projectId}/deliveries 400", List.of(MALFORMED_UUIDS)),
          Map.entry(
              "get /v1/console/projects/{projectId}/deliveries 403",
              List.of(MIRROR_UNVERIFIED_EMAIL)),
          Map.entry(
              "get /v1/console/projects/{projectId}/deliveries 404",
              List.of(MIRROR_CROSS_TENANT, PROJECT_CROSS_TENANT)),
          Map.entry(
              "get /v1/console/projects/{projectId}/deliveries/{deliveryId} 400",
              List.of(MALFORMED_UUIDS)),
          Map.entry(
              "get /v1/console/projects/{projectId}/deliveries/{deliveryId} 403",
              List.of(MIRROR_UNVERIFIED_EMAIL)),
          Map.entry(
              "get /v1/console/projects/{projectId}/deliveries/{deliveryId} 404",
              List.of(MIRROR_CROSS_TENANT, PROJECT_CROSS_TENANT)),
          Map.entry(
              "get /v1/console/projects/{projectId}/deliveries/{deliveryId}/attempts 400",
              List.of(MALFORMED_UUIDS)),
          Map.entry(
              "get /v1/console/projects/{projectId}/deliveries/{deliveryId}/attempts 403",
              List.of(MIRROR_UNVERIFIED_EMAIL)),
          Map.entry(
              "get /v1/console/projects/{projectId}/deliveries/{deliveryId}/attempts 404",
              List.of(MIRROR_CROSS_TENANT, PROJECT_CROSS_TENANT)),
          Map.entry(
              "get /v1/console/projects/{projectId}/deliveries/{deliveryId}/cycles 400",
              List.of(MALFORMED_UUIDS)),
          Map.entry(
              "get /v1/console/projects/{projectId}/deliveries/{deliveryId}/cycles 403",
              List.of(MIRROR_UNVERIFIED_EMAIL)),
          Map.entry(
              "get /v1/console/projects/{projectId}/deliveries/{deliveryId}/cycles 404",
              List.of(MIRROR_CROSS_TENANT, PROJECT_CROSS_TENANT)),
          Map.entry(
              "post /v1/console/projects/{projectId}/endpoints 400",
              List.of(
                  CONSOLE_ENDPOINTS
                      + "givenInvalidUrlOrEventType_whenWritingThroughConsole_then400SameProblemAsMachineApi",
                  MALFORMED_UUIDS)),
          Map.entry(
              "post /v1/console/projects/{projectId}/endpoints 403",
              List.of(
                  CONSOLE_ENDPOINTS
                      + "givenViewer_whenCreateEndpointThroughConsole_then403AndNoEndpoint",
                  MIRROR_MATRIX,
                  MIRROR_UNVERIFIED_EMAIL)),
          Map.entry(
              "post /v1/console/projects/{projectId}/endpoints 404",
              List.of(
                  CONSOLE_ENDPOINTS
                      + "givenOrganizationDeactivatedAfterAuthorization_whenConsoleCreateEndpoint_then404AndNoEndpoint",
                  MIRROR_CROSS_TENANT,
                  PROJECT_CROSS_TENANT)),
          Map.entry(
              "post /v1/console/projects/{projectId}/endpoints 409",
              List.of(
                  CONSOLE_ENDPOINTS
                      + "givenDuplicateUrl_whenCreateOrUpdateThroughConsole_then409ConsoleConflict")),
          Map.entry(
              "post /v1/console/projects/{projectId}/endpoints 415",
              List.of(
                  CONSOLE_ENDPOINTS
                      + "givenUnsupportedContentType_whenWritingThroughConsole_then415ConsoleUnsupportedMediaType")),
          Map.entry(
              "post /v1/console/projects/{projectId}/endpoints 503",
              List.of(
                  CONSOLE_ENDPOINTS
                      + "givenSigningKeyMissing_whenConsoleCreateEndpoint_then503SigningUnavailable")),
          Map.entry(
              "patch /v1/console/projects/{projectId}/endpoints/{endpointId} 400",
              List.of(MALFORMED_UUIDS)),
          Map.entry(
              "patch /v1/console/projects/{projectId}/endpoints/{endpointId} 403",
              List.of(MIRROR_MATRIX, MIRROR_UNVERIFIED_EMAIL)),
          Map.entry(
              "patch /v1/console/projects/{projectId}/endpoints/{endpointId} 404",
              List.of(MIRROR_CROSS_TENANT, PROJECT_CROSS_TENANT)),
          Map.entry(
              "patch /v1/console/projects/{projectId}/endpoints/{endpointId} 409",
              List.of(
                  CONSOLE_ENDPOINTS
                      + "givenDuplicateUrl_whenCreateOrUpdateThroughConsole_then409ConsoleConflict")),
          Map.entry(
              "patch /v1/console/projects/{projectId}/endpoints/{endpointId} 415",
              List.of(
                  CONSOLE_ENDPOINTS
                      + "givenUnsupportedContentType_whenWritingThroughConsole_then415ConsoleUnsupportedMediaType")),
          Map.entry(
              "delete /v1/console/projects/{projectId}/endpoints/{endpointId} 400",
              List.of(MALFORMED_UUIDS)),
          Map.entry(
              "delete /v1/console/projects/{projectId}/endpoints/{endpointId} 403",
              List.of(MIRROR_MATRIX, MIRROR_UNVERIFIED_EMAIL)),
          Map.entry(
              "delete /v1/console/projects/{projectId}/endpoints/{endpointId} 404",
              List.of(MIRROR_CROSS_TENANT, PROJECT_CROSS_TENANT)),
          Map.entry(
              "post /v1/console/projects/{projectId}/endpoints/{endpointId}/enable 400",
              List.of(MALFORMED_UUIDS)),
          Map.entry(
              "post /v1/console/projects/{projectId}/endpoints/{endpointId}/enable 403",
              List.of(MIRROR_MATRIX, MIRROR_UNVERIFIED_EMAIL)),
          Map.entry(
              "post /v1/console/projects/{projectId}/endpoints/{endpointId}/enable 404",
              List.of(MIRROR_CROSS_TENANT, PROJECT_CROSS_TENANT)),
          Map.entry(
              "post /v1/console/projects/{projectId}/endpoints/{endpointId}/disable 400",
              List.of(MALFORMED_UUIDS)),
          Map.entry(
              "post /v1/console/projects/{projectId}/endpoints/{endpointId}/disable 403",
              List.of(MIRROR_MATRIX, MIRROR_UNVERIFIED_EMAIL)),
          Map.entry(
              "post /v1/console/projects/{projectId}/endpoints/{endpointId}/disable 404",
              List.of(MIRROR_CROSS_TENANT, PROJECT_CROSS_TENANT)),
          Map.entry(
              "post /v1/console/projects/{projectId}/endpoints/{endpointId}/rotate-secret 400",
              List.of(MALFORMED_UUIDS)),
          Map.entry(
              "post /v1/console/projects/{projectId}/endpoints/{endpointId}/rotate-secret 403",
              List.of(MIRROR_MATRIX, MIRROR_UNVERIFIED_EMAIL)),
          Map.entry(
              "post /v1/console/projects/{projectId}/endpoints/{endpointId}/rotate-secret 404",
              List.of(MIRROR_CROSS_TENANT, PROJECT_CROSS_TENANT)),
          Map.entry(
              "post /v1/console/projects/{projectId}/endpoints/{endpointId}/rotate-secret 503",
              List.of(
                  CONSOLE_ENDPOINTS
                      + "givenSigningKeyMissing_whenConsoleCreateEndpoint_then503SigningUnavailable")),
          Map.entry(
              "put /v1/console/projects/{projectId}/endpoints/{endpointId}/subscriptions/{eventType} 400",
              List.of(
                  CONSOLE_ENDPOINTS
                      + "givenInvalidUrlOrEventType_whenWritingThroughConsole_then400SameProblemAsMachineApi",
                  MALFORMED_UUIDS)),
          Map.entry(
              "put /v1/console/projects/{projectId}/endpoints/{endpointId}/subscriptions/{eventType} 403",
              List.of(MIRROR_MATRIX, MIRROR_UNVERIFIED_EMAIL)),
          Map.entry(
              "put /v1/console/projects/{projectId}/endpoints/{endpointId}/subscriptions/{eventType} 404",
              List.of(MIRROR_CROSS_TENANT, PROJECT_CROSS_TENANT)),
          Map.entry(
              "put /v1/console/projects/{projectId}/endpoints/{endpointId}/subscriptions/{eventType} 409",
              List.of(
                  CONSOLE_ENDPOINTS
                      + "givenEndpointAtSubscriptionLimit_whenSubscribeThroughConsole_then409AndNoAuditRow")),
          Map.entry(
              "delete /v1/console/projects/{projectId}/endpoints/{endpointId}/subscriptions/{eventType} 400",
              List.of(MALFORMED_UUIDS)),
          Map.entry(
              "delete /v1/console/projects/{projectId}/endpoints/{endpointId}/subscriptions/{eventType} 403",
              List.of(MIRROR_MATRIX, MIRROR_UNVERIFIED_EMAIL)),
          Map.entry(
              "delete /v1/console/projects/{projectId}/endpoints/{endpointId}/subscriptions/{eventType} 404",
              List.of(MIRROR_CROSS_TENANT, PROJECT_CROSS_TENANT)),
          Map.entry(
              "post /v1/console/projects/{projectId}/deliveries/{deliveryId}/replay 400",
              List.of(MIRROR_INVALID_REPLAYS, MALFORMED_UUIDS)),
          Map.entry(
              "post /v1/console/projects/{projectId}/deliveries/{deliveryId}/replay 403",
              List.of(MIRROR_MATRIX, MIRROR_UNVERIFIED_EMAIL)),
          Map.entry(
              "post /v1/console/projects/{projectId}/deliveries/{deliveryId}/replay 404",
              List.of(MIRROR_INVALID_REPLAYS, MIRROR_CROSS_TENANT, PROJECT_CROSS_TENANT)),
          Map.entry(
              "post /v1/console/projects/{projectId}/deliveries/{deliveryId}/replay 409",
              List.of(MIRROR_INVALID_REPLAYS)),
          Map.entry(
              "post /v1/console/projects/{projectId}/deliveries/{deliveryId}/replay 415",
              List.of(MIRROR_INVALID_REPLAYS)),
          Map.entry(
              "post /v1/console/projects/{projectId}/deliveries/{deliveryId}/replay 429",
              List.of(
                  CONSOLE_DELIVERIES
                      + "givenReplayQuotaExhaustedByMachineClient_whenConsoleReplay_then429")),
          Map.entry(
              "post /v1/console/projects/{projectId}/deliveries/{deliveryId}/replay 503",
              List.of(
                  CONSOLE_DELIVERIES
                      + "givenSigningKeyMissing_whenConsoleReplay_then503SigningUnavailableAndNoCycle")),
          Map.entry(
              OpenApiContract.UNMATCHED + " 400",
              List.of(
                  CONSOLE
                      + "givenRawConsolePathWithPathParameter_whenRequested_then400PathRejected",
                  CONSOLE
                      + "givenPathParameterInPrefix_whenValidRequestWithKey_then400PathRejectedProblem",
                  SECURITY
                      + "givenPathParameterInPrefix_whenValidRequestWithKey_then400PathRejectedProblem",
                  SECURITY
                      + "givenEncodedPercentInPath_whenValidRequestWithKey_then400PathRejectedProblem",
                  SECURITY
                      + "givenNonStandardMethod_whenValidRequestWithKey_then400PathRejectedProblem",
                  SECURITY + "givenDoubleSlashPath_whenRequestWithKey_thenRejected400",
                  SECURITY + "givenDotSegmentPath_whenRequestWithKey_thenRejected400",
                  SECURITY + "givenOtherNonCanonicalTarget_whenRequestWithKey_thenRejected400",
                  SECURITY + "givenEncodedSlashNulOrMalformedEscape_whenRequest_thenReturns400")),
          Map.entry(
              OpenApiContract.UNMATCHED + " 401",
              List.of(
                  SECURITY + "givenUnknownOrMixedCasePath_whenRequestWithoutKey_thenReturns401",
                  SECURITY + "givenApiPath_whenHeadWithoutKey_thenReturns401WithChallenge",
                  SECURITY + "givenApiPath_whenOptionsWithoutKey_thenReturns401WithChallenge",
                  MANAGEMENT + "givenPublicPort_whenRequestingAnyActuatorPath_thenNeverServed")),
          Map.entry(
              OpenApiContract.UNMATCHED + " 404",
              List.of(
                  SECURITY + "givenUnknownPath_whenRequestWithKey_thenReturns404ProblemDetail",
                  SECURITY + "givenMixedCasePath_whenRequestWithKey_thenReturns404",
                  MANAGEMENT + "givenPublicPort_whenRequestingAnyActuatorPath_thenNeverServed")),
          Map.entry(
              OpenApiContract.UNMATCHED + " 405",
              List.of(
                  SECURITY + "givenWrongMethod_whenRequestWithKey_thenReturns405ProblemDetail",
                  SECURITY + "givenTraceMethod_whenRequest_thenReturns405",
                  STATUS + "givenApiKey_whenHeadOnPathWithoutGetOperation_then405WithAllow")),
          Map.entry(
              OpenApiContract.UNMATCHED + " 200",
              List.of(
                  STATUS
                      + "givenApiKey_whenOptionsOnEveryDocumentedPath_then200WithAllowListingItsMethods")));

  /**
   * Documented statuses no test can produce, each with the reason. Empty today: every documented
   * status is produced by a real request. The set is checked against the document so it cannot
   * outlive a status.
   */
  private static final Map<String, String> UNPROVABLE = Map.of();

  private static final String READ_ROUTES_NO_STORE =
      "givenOwnedDeliveryAndEvent_whenReadingEveryReadRoute_thenEach200CarriesCacheControlNoStore";
  private static final String ENDPOINT_ISOLATION = "isolatesAnExistingEndpointAcrossEveryOperation";
  private static final String ENDPOINT_DATA_NO_STORE =
      "givenEndpointAndSubscription_whenReadingUpdatingOrSubscribing_thenEachResponseIsNoStore";

  /**
   * Every 2xx response documented with a required {@code Cache-Control: no-store}, to the HTTP test
   * that asserts it through {@code OpenApiContract} (which checks the required header and its
   * value); the evidence check makes each test really assert that operation and status (CodeRabbit
   * PR #35: delivery, event, endpoint and subscription data are never stored by caches).
   */
  private static final Map<String, String> NO_STORE_PROOFS =
      Map.ofEntries(
          Map.entry(
              "post /v1/events 202",
              READ + "givenOwnedEvent_whenGetEvent_then200WithCanonicalDataAndCacheControlNoStore"),
          Map.entry("get /v1/events/{eventId} 200", READ + READ_ROUTES_NO_STORE),
          Map.entry("get /v1/events/{eventId}/deliveries 200", READ + READ_ROUTES_NO_STORE),
          Map.entry("get /v1/deliveries 200", READ + READ_ROUTES_NO_STORE),
          Map.entry("get /v1/deliveries/{deliveryId} 200", READ + READ_ROUTES_NO_STORE),
          Map.entry("get /v1/deliveries/{deliveryId}/attempts 200", READ + READ_ROUTES_NO_STORE),
          Map.entry("get /v1/deliveries/{deliveryId}/cycles 200", READ + READ_ROUTES_NO_STORE),
          Map.entry("post /v1/endpoints 201", SECURITY + ENDPOINT_ISOLATION),
          Map.entry(
              "post /v1/endpoints/{endpointId}/rotate-secret 200", SECURITY + ENDPOINT_ISOLATION),
          Map.entry("get /v1/endpoints 200", STATUS + ENDPOINT_DATA_NO_STORE),
          Map.entry("get /v1/endpoints/{endpointId} 200", STATUS + ENDPOINT_DATA_NO_STORE),
          Map.entry("patch /v1/endpoints/{endpointId} 200", STATUS + ENDPOINT_DATA_NO_STORE),
          Map.entry(
              "put /v1/endpoints/{endpointId}/subscriptions/{eventType} 201",
              STATUS + ENDPOINT_DATA_NO_STORE),
          Map.entry(
              "put /v1/endpoints/{endpointId}/subscriptions/{eventType} 200",
              STATUS + ENDPOINT_DATA_NO_STORE),
          Map.entry(
              "get /v1/endpoints/{endpointId}/subscriptions 200", STATUS + ENDPOINT_DATA_NO_STORE),
          Map.entry(
              "get /v1/console/me 200",
              CONSOLE + "givenValidToken_whenGetMe_thenUserProvisionedAnd200NoStore"),
          Map.entry(
              "delete /v1/console/me 202",
              ACCOUNT_DELETION + "givenKeycloakDown_whenDeleteMe_then202AndUserCannotCallConsole"),
          Map.entry(
              "delete /v1/console/me 204",
              ACCOUNT_DELETION
                  + "givenMemberOnly_whenDeleteMe_then204UserAnonymisedAndMembershipsRemoved"),
          Map.entry(
              "post /v1/console/organizations/{organizationId}/deactivate 200",
              DEACTIVATION + "givenOwner_whenDeactivate_then200KeysRevokedAndMachineApi401"),
          Map.entry(
              "get /v1/console/organizations 200",
              ORGANIZATIONS
                  + "givenMember_whenListOrganizations_thenActiveOrganizationsByNameWithRole"),
          Map.entry(
              "post /v1/console/organizations 201",
              ORGANIZATIONS
                  + "givenVerifiedUser_whenCreateOrganization_then201OwnerMembershipAndAuditRow"),
          Map.entry(
              "get /v1/console/organizations/{organizationId} 200",
              ORGANIZATIONS + "givenMember_whenGetOrganization_then200WithCallersRole"),
          Map.entry(
              "patch /v1/console/organizations/{organizationId} 200",
              ORGANIZATIONS + "givenAdmin_whenRenameOrganization_then200AndAuditRow"),
          Map.entry(
              "get /v1/console/organizations/{organizationId}/members 200",
              MEMBERS + "givenMembersPage_whenCursorFollowed_thenAllMembersOnceInOrder"),
          Map.entry(
              "patch /v1/console/organizations/{organizationId}/members/{userId} 200",
              MEMBERS + "givenAdmin_whenChangeDeveloperToViewer_then200"),
          Map.entry(
              "delete /v1/console/organizations/{organizationId}/members/{userId} 204",
              MEMBERS + "givenDeveloper_whenLeave_then204AndMembershipLeftAudit"),
          Map.entry(
              "get /v1/console/organizations/{organizationId}/audit-events 200",
              AUDIT_LOG + "givenAuditEvents_whenReadByAdmin_thenNewestFirstAndNoSecrets"),
          Map.entry(
              "post /v1/console/organizations/{organizationId}/invitations 201",
              INVITATIONS + "givenOwner_whenInviteAndInviteeAccepts_thenMembershipWithInvitedRole"),
          Map.entry(
              "get /v1/console/organizations/{organizationId}/invitations 200",
              INVITATIONS + "givenCreatedInvitation_whenListed_thenNoTokenInResponse"),
          Map.entry(
              "delete /v1/console/organizations/{organizationId}/invitations/{invitationId} 204",
              INVITATIONS + "givenOwner_whenRevokeInvitation_then204AndAuditRow"),
          Map.entry(
              "post /v1/console/invitations/accept 200",
              INVITATIONS + "givenOwner_whenInviteAndInviteeAccepts_thenMembershipWithInvitedRole"),
          Map.entry(
              "get /v1/console/organizations/{organizationId}/projects 200",
              PROJECTS + "givenMember_whenListProjects_thenOrganizationsProjectsByName"),
          Map.entry(
              "post /v1/console/organizations/{organizationId}/projects 201",
              PROJECTS + "givenAdmin_whenCreateProject_then201AndAuditRow"),
          Map.entry(
              "get /v1/console/projects/{projectId} 200",
              PROJECTS + "givenMember_whenGetProject_then200"),
          Map.entry(
              "patch /v1/console/projects/{projectId} 200",
              PROJECTS + "givenAdmin_whenRenameProject_then200AndAuditRow"),
          Map.entry(
              "get /v1/console/projects/{projectId}/api-keys 200",
              API_KEYS + "givenCreatedKey_whenListed_thenNoSecretAndHashNotExposed"),
          Map.entry(
              "post /v1/console/projects/{projectId}/api-keys 201",
              API_KEYS
                  + "givenDeveloper_whenCreateApiKey_then201SecretOnceAndKeyAuthenticatesMachineApi"),
          Map.entry(
              "delete /v1/console/projects/{projectId}/api-keys/{apiKeyId} 204",
              API_KEYS + "givenRevokedKey_whenUsedOnMachineApi_then401"),
          Map.entry("get /v1/console/projects/{projectId}/endpoints 200", MIRROR_ENDPOINT_READS),
          Map.entry(
              "post /v1/console/projects/{projectId}/endpoints 201",
              CONSOLE_ENDPOINTS
                  + "givenDeveloper_whenCreateEndpointThroughConsole_then201SameBodyAsMachineApiAndAuditRow"),
          Map.entry(
              "get /v1/console/projects/{projectId}/endpoints/{endpointId} 200",
              MIRROR_ENDPOINT_READS),
          Map.entry(
              "patch /v1/console/projects/{projectId}/endpoints/{endpointId} 200",
              MIRROR_MUTATIONS),
          Map.entry(
              "delete /v1/console/projects/{projectId}/endpoints/{endpointId} 204",
              MIRROR_MUTATIONS),
          Map.entry(
              "post /v1/console/projects/{projectId}/endpoints/{endpointId}/enable 200",
              MIRROR_MUTATIONS),
          Map.entry(
              "post /v1/console/projects/{projectId}/endpoints/{endpointId}/disable 200",
              MIRROR_MUTATIONS),
          Map.entry(
              "post /v1/console/projects/{projectId}/endpoints/{endpointId}/rotate-secret 200",
              MIRROR_MUTATIONS),
          Map.entry(
              "put /v1/console/projects/{projectId}/endpoints/{endpointId}/subscriptions/{eventType} 201",
              MIRROR_MUTATIONS),
          Map.entry(
              "put /v1/console/projects/{projectId}/endpoints/{endpointId}/subscriptions/{eventType} 200",
              MIRROR_MUTATIONS),
          Map.entry(
              "delete /v1/console/projects/{projectId}/endpoints/{endpointId}/subscriptions/{eventType} 204",
              MIRROR_MUTATIONS),
          Map.entry(
              "get /v1/console/projects/{projectId}/endpoints/{endpointId}/subscriptions 200",
              MIRROR_ENDPOINT_READS),
          Map.entry(
              "get /v1/console/projects/{projectId}/events/{eventId} 200",
              CONSOLE_EVENTS + "givenEvent_whenReadThroughConsoleAndMachineApi_thenSameBody"),
          Map.entry(
              "get /v1/console/projects/{projectId}/events/{eventId}/deliveries 200",
              CONSOLE_DELIVERIES
                  + "givenConsoleEventDeliveries_whenListed_thenSameBodyAsMachineEventDeliveries"),
          Map.entry(
              "get /v1/console/projects/{projectId}/deliveries 200",
              CONSOLE_DELIVERIES + "givenViewer_whenListDeliveries_then200SameItemsAsMachineApi"),
          Map.entry(
              "get /v1/console/projects/{projectId}/deliveries/{deliveryId} 200",
              CONSOLE_DELIVERIES
                  + "givenDeliveryHistory_whenReadThroughConsoleAndMachineApi_thenSameBodies"),
          Map.entry(
              "get /v1/console/projects/{projectId}/deliveries/{deliveryId}/attempts 200",
              CONSOLE_DELIVERIES
                  + "givenDeliveryHistory_whenReadThroughConsoleAndMachineApi_thenSameBodies"),
          Map.entry(
              "get /v1/console/projects/{projectId}/deliveries/{deliveryId}/cycles 200",
              CONSOLE_DELIVERIES
                  + "givenDeliveryHistory_whenReadThroughConsoleAndMachineApi_thenSameBodies"),
          Map.entry(
              "post /v1/console/projects/{projectId}/deliveries/{deliveryId}/replay 202",
              CONSOLE_DELIVERIES
                  + "givenDeveloper_whenReplayThroughConsole_then202ActorUserRecordedAndAuditRow"),
          Map.entry(
              "post /v1/console/projects/{projectId}/deliveries/{deliveryId}/replay 200",
              CONSOLE_DELIVERIES
                  + "givenIdempotentConsoleReplayRepeat_whenReplayed_then200AndNoSecondAuditRow"));

  /**
   * 2xx responses with a body that are not {@code no-store}, each with the reason. A POST response
   * without explicit freshness information is not stored by caches (RFC 9111 section 3, RFC 9110
   * section 9.3.3), and the replay response holds no endpoint or delivery history.
   */
  private static final Map<String, String> CACHEABLE_DATA_RESPONSES =
      Map.of(
          "post /v1/deliveries/{deliveryId}/replay 202",
          "POST response without freshness information; ids and status of the new cycle only",
          "post /v1/deliveries/{deliveryId}/replay 200",
          "POST response without freshness information; ids and status of the replayed cycle only");

  @Test
  void
      givenEvery2xxResponseWithBody_whenInspectingCacheControl_thenNoStoreUnlessListedAsCacheable() {
    // Given: every documented 2xx response with content, and those declaring no-store
    Set<String> withBody = new TreeSet<>();
    Set<String> noStore = new TreeSet<>();
    for (Operation operation : OpenApiContract.operations()) {
      Map<?, ?> responses = at(operation.definition(), "responses");
      for (Object status : responses.keySet()) {
        if (!status.toString().startsWith("2")) continue;
        Map<?, ?> response = resolve(object(responses.get(status)));
        String key = operation.key(status.toString());
        if (response.get("content") != null) withBody.add(key);
        if (response.get("headers") instanceof Map<?, ?> headers
            && headers.get("Cache-Control") instanceof Map<?, ?> cacheControl) {
          assertThat(cacheControl.get("required")).as(key).isEqualTo(true);
          assertThat(at(cacheControl, "schema").get("const")).as(key).isEqualTo("no-store");
          noStore.add(key);
        }
      }
    }

    // Then: the no-store responses are exactly the proven ones, and every other response with a
    // body is a listed, explained exception
    assertThat(noStore).containsExactlyInAnyOrderElementsOf(NO_STORE_PROOFS.keySet());
    Set<String> cacheable = new TreeSet<>(withBody);
    cacheable.removeAll(noStore);
    assertThat(cacheable).containsExactlyInAnyOrderElementsOf(CACHEABLE_DATA_RESPONSES.keySet());
    CACHEABLE_DATA_RESPONSES.values().forEach(reason -> assertThat(reason).isNotBlank());
  }

  /** The test that reproduces each problem component's example over HTTP. */
  private static final Map<String, String> EXAMPLE_PROOFS =
      Map.ofEntries(
          Map.entry("BadRequest", examples()),
          Map.entry("Unauthorized", examples()),
          Map.entry("NotFound", examples()),
          Map.entry("MethodNotAllowed", examples()),
          Map.entry("Conflict", examples()),
          Map.entry("PayloadTooLarge", examples()),
          Map.entry("UnsupportedMediaType", examples()),
          Map.entry("RateLimited", examples()),
          Map.entry("PathRejected", examples()),
          Map.entry(
              "InternalError",
              FAULT
                  + "givenUnexpectedDatabaseFault_whenCallingEveryOperation_then500GenericProblemDocumented"),
          Map.entry(
              "ServiceUnavailable",
              POOL
                  + "givenPoolExhaustedDuringAuthentication_whenRequest_then503WithRetryAfterProblem"),
          Map.entry(
              "SigningUnavailable",
              SIGNING
                  + "givenNoSigningKey_whenCreatingEndpoint_then503SigningUnavailableAndNothingWritten"),
          Map.entry(
              "ConsoleUnauthorized",
              CONSOLE
                  + "givenNoAuthorizationHeader_whenCallingEveryConsoleRoute_then401ConsoleProblemDocumented"),
          Map.entry(
              "ConsoleInternalError",
              CONSOLE_FAILURE
                  + "givenUnexpectedFailure_whenCallingEveryConsoleRoute_then500Documented"),
          Map.entry(
              "ConsoleBadRequest",
              ORGANIZATIONS + "givenMalformedUuid_whenGetOrganization_then400"),
          Map.entry(
              "ConsoleNotFound", ORGANIZATIONS + "givenNonMember_whenGetOrganization_then404"),
          Map.entry(
              "ConsoleForbidden",
              ORGANIZATIONS + "givenViewer_whenRenameOrganization_then403InsufficientRole"),
          Map.entry(
              "EmailNotVerified",
              ORGANIZATIONS
                  + "givenUnverifiedEmail_whenCreateOrganization_then403EmailNotVerified"),
          Map.entry(
              "LastOwnerConflict", MEMBERS + "givenSoleOwner_whenDemoteSelf_then409LastOwner"),
          Map.entry(
              "AccountDeletionLastOwner",
              ACCOUNT_DELETION
                  + "givenSoleOwnerOfActiveOrganization_whenDeleteMe_then409LastOwnerWithOrganizationIds"),
          Map.entry(
              "OrganizationLimitReached",
              ORGANIZATIONS
                  + "givenOwnerAtLimit_whenCreateOrganization_then409OrganizationLimitReached"),
          Map.entry(
              "AlreadyMember",
              INVITATIONS + "givenExistingMember_whenInvited_then409AlreadyMember"),
          Map.entry(
              "InvitationAddressUnavailable",
              INVITATIONS
                  + "givenVerifiedDeletionPendingUser_whenInvited_then409InvitationAddressUnavailableAndNoInvitation"),
          Map.entry(
              "InvitationLimitReached",
              INVITATIONS + "givenFiftyOpenInvitations_whenAnotherCreated_then409"),
          Map.entry(
              "InvitationInvalid",
              INVITATIONS + "givenExpiredInvitation_whenAccepted_then404InvitationInvalid"),
          Map.entry(
              "InvitationEmailMismatch",
              INVITATIONS
                  + "givenDifferentVerifiedEmail_whenAccepted_then403EmailMismatchAndInvitationStaysOpen"),
          Map.entry(
              "ProjectConflict",
              PROJECTS + "givenDuplicateNameAndEnvironment_whenCreateProject_then409"),
          Map.entry(
              "ApiKeyLimitReached",
              API_KEYS + "givenTwentyActiveKeys_whenAnotherCreated_then409ApiKeyLimitReached"),
          Map.entry(
              "ConsoleConflict",
              CONSOLE_ENDPOINTS
                  + "givenDuplicateUrl_whenCreateOrUpdateThroughConsole_then409ConsoleConflict"),
          Map.entry(
              "ConsoleUnsupportedMediaType",
              CONSOLE_ENDPOINTS
                  + "givenUnsupportedContentType_whenWritingThroughConsole_then415ConsoleUnsupportedMediaType"),
          Map.entry(
              "ConsoleRateLimited",
              CONSOLE_RATE_LIMIT
                  + "givenRequestLimitThree_whenFourthRequestInWindow_then429ConsoleRateLimitedWithRetryAfter"));

  /**
   * Every {@code x-problem-alternatives} entry ({@code "<method> <path> <status> <component>"}) to
   * the HTTP tests whose responses were checked against that alternative component (step A.4 of
   * {@code docs/AUTH_PLAN.md}): one status that answers with more than one problem type.
   */
  private static final Map<String, List<String>> ALTERNATIVE_PROOFS =
      Map.ofEntries(
          Map.entry(
              "post /v1/console/organizations/{organizationId}/deactivate 403 EmailNotVerified",
              List.of(
                  DEACTIVATION + "givenUnverifiedEmail_whenDeactivate_then403EmailNotVerified")),
          Map.entry(
              "post /v1/console/organizations/{organizationId}/invitations 403 EmailNotVerified",
              List.of(INVITATIONS_UNVERIFIED_EMAIL)),
          Map.entry(
              "post /v1/console/organizations/{organizationId}/invitations 409"
                  + " InvitationAddressUnavailable",
              List.of(
                  INVITATIONS
                      + "givenVerifiedDeletionPendingUser_whenInvited_then409InvitationAddressUnavailableAndNoInvitation",
                  INVITATIONS
                      + "givenConcurrentInviteCreationDuringDeletionPending_whenSerializedOnAddressLock_thenWaitsAndRejects409")),
          Map.entry(
              "post /v1/console/organizations/{organizationId}/invitations 409"
                  + " InvitationLimitReached",
              List.of(
                  INVITATIONS + "givenFiftyOpenInvitations_whenAnotherCreated_then409",
                  INVITATIONS
                      + "givenFiftyPendingAndExpiredInvitation_whenReplaced_then409AndOldRowUnchanged")),
          Map.entry(
              "get /v1/console/organizations/{organizationId}/invitations 403 EmailNotVerified",
              List.of(INVITATIONS_UNVERIFIED_EMAIL)),
          Map.entry(
              "delete /v1/console/organizations/{organizationId}/invitations/{invitationId} 403"
                  + " EmailNotVerified",
              List.of(INVITATIONS_UNVERIFIED_EMAIL)),
          Map.entry(
              "post /v1/console/invitations/accept 403 EmailNotVerified",
              List.of(INVITATIONS + "givenUnverifiedEmail_whenAccepted_then403EmailNotVerified")),
          Map.entry(
              "post /v1/console/invitations/accept 409 OrganizationLimitReached",
              List.of(
                  INVITATIONS
                      + "givenMembershipLimitReached_whenAccepted_then409MembershipLimitReached")),
          Map.entry(
              "post /v1/console/organizations/{organizationId}/projects 403 EmailNotVerified",
              List.of(PROJECTS_UNVERIFIED_EMAIL)),
          Map.entry(
              "patch /v1/console/projects/{projectId} 403 EmailNotVerified",
              List.of(PROJECTS_UNVERIFIED_EMAIL)),
          Map.entry(
              "post /v1/console/projects/{projectId}/api-keys 403 EmailNotVerified",
              List.of(API_KEYS_UNVERIFIED_EMAIL)),
          Map.entry(
              "delete /v1/console/projects/{projectId}/api-keys/{apiKeyId} 403 EmailNotVerified",
              List.of(API_KEYS_UNVERIFIED_EMAIL)),
          Map.entry(
              "post /v1/console/projects/{projectId}/endpoints 403 EmailNotVerified",
              List.of(MIRROR_UNVERIFIED_EMAIL)),
          Map.entry(
              "patch /v1/console/projects/{projectId}/endpoints/{endpointId} 403 EmailNotVerified",
              List.of(MIRROR_UNVERIFIED_EMAIL)),
          Map.entry(
              "delete /v1/console/projects/{projectId}/endpoints/{endpointId} 403 EmailNotVerified",
              List.of(MIRROR_UNVERIFIED_EMAIL)),
          Map.entry(
              "post /v1/console/projects/{projectId}/endpoints/{endpointId}/enable 403 EmailNotVerified",
              List.of(MIRROR_UNVERIFIED_EMAIL)),
          Map.entry(
              "post /v1/console/projects/{projectId}/endpoints/{endpointId}/disable 403 EmailNotVerified",
              List.of(MIRROR_UNVERIFIED_EMAIL)),
          Map.entry(
              "post /v1/console/projects/{projectId}/endpoints/{endpointId}/rotate-secret 403 EmailNotVerified",
              List.of(MIRROR_UNVERIFIED_EMAIL)),
          Map.entry(
              "put /v1/console/projects/{projectId}/endpoints/{endpointId}/subscriptions/{eventType} 403 EmailNotVerified",
              List.of(MIRROR_UNVERIFIED_EMAIL)),
          Map.entry(
              "delete /v1/console/projects/{projectId}/endpoints/{endpointId}/subscriptions/{eventType} 403 EmailNotVerified",
              List.of(MIRROR_UNVERIFIED_EMAIL)),
          Map.entry(
              "post /v1/console/projects/{projectId}/deliveries/{deliveryId}/replay 403 EmailNotVerified",
              List.of(MIRROR_UNVERIFIED_EMAIL)),
          Map.entry(
              "post /v1/console/projects/{projectId}/deliveries/{deliveryId}/replay 429 RateLimited",
              List.of(
                  CONSOLE_DELIVERIES
                      + "givenReplayQuotaExhaustedByMachineClient_whenConsoleReplay_then429")));

  @Test
  void
      givenProblemAlternatives_whenComparedWithComponentsAndProofs_thenEachIsADistinctComponentOfItsStatusAndProven() {
    // Given: every x-problem-alternatives entry of the document
    Map<String, String> declared = new TreeMap<>();
    for (Operation operation : OpenApiContract.operations()) {
      for (String status : operation.statuses()) {
        Map<?, ?> response = object(at(operation.definition(), "responses").get(status));
        for (String name : OpenApiContract.problemAlternatives(operation, status)) {
          declared.put(operation.key(status) + " " + name, status);
          // Then: a component other than the referenced one, whose example has this status
          assertThat(response.get("$ref")).as(name).isNotEqualTo(RESPONSES + name);
          assertThat(OpenApiContract.problemExample(name).get("status").toString())
              .as("%s of %s", name, operation.key(status))
              .isEqualTo(status);
        }
      }
      if (operation.definition().get(OpenApiContract.PROBLEM_ALTERNATIVES) instanceof Map<?, ?> m) {
        assertThat(operation.statuses()).as("%s", operation).containsAll(names(m));
      }
    }

    // Then: every declared alternative is proven, and no proof names an undeclared one
    assertThat(ALTERNATIVE_PROOFS.keySet()).containsExactlyInAnyOrderElementsOf(declared.keySet());
    ALTERNATIVE_PROOFS.values().forEach(tests -> assertThat(tests).isNotEmpty());
    assertThat(declared).hasSize(22);
  }

  /**
   * Receiver-response semantics of {@code webhooks.eventDelivered}, proven on the transport, end to
   * end and, for the response body that is never stored, on the attempts table.
   */
  private static final Map<String, List<String>> WEBHOOK_PROOFS =
      Map.of(
          "2XX",
          List.of(
              TRANSPORT + "givenHttpStatus_whenSend_thenOutcomeAndErrorCodeMatch",
              E2E
                  + "givenSubscribedTlsReceiver_whenEventIngestedOverHttp_thenDeliveredAndSignatureVerifiedIndependently",
              TRANSPORT + "givenOversizedBody_whenSend_thenBodyTruncatedToCapAndStatusPreserved",
              "com.hookrelay.delivery.transport.SsrfSafeWebhookTransportDeadlineIntegrationTest#"
                  + "givenBodyFarBeyondTheCapStreamedSlowly_whenSend_thenReadStopsAtTheCapAndStatusDecides",
              TRANSPORT
                  + "givenEncodedResponseBody_whenSend_thenBodyIsNotDecodedAndTheStatusDecidesTheOutcome",
              TRANSPORT + "givenBodyAroundTheCap_whenSend_thenOnlyABodyBeyondTheCapIsCut",
              TRANSPORT + "givenSignedDelivery_whenSend_thenRequestCarriesOnlyTheDocumentedHeaders",
              "com.hookrelay.delivery.repository.DeliveryStoreIntegrationTest#"
                  + "databaseRejectsCrossProjectReferencesInvalidStateAndRawResponseStorage"),
          "408",
          List.of(TRANSPORT + "givenHttpStatus_whenSend_thenOutcomeAndErrorCodeMatch"),
          "429",
          List.of(
              TRANSPORT + "givenHttpStatus_whenSend_thenOutcomeAndErrorCodeMatch",
              TRANSPORT
                  + "givenRetryAfterLongMaxOn429_whenSend_thenStatus429AndRetryAtClampedTo24Hours",
              SCHEDULER + "givenRetryAfterAboveMaxRetryAfter_whenComputing_thenClampedToOneHour"),
          "5XX",
          List.of(
              TRANSPORT + "givenHttpStatus_whenSend_thenOutcomeAndErrorCodeMatch",
              E2E
                  + "givenReceiverReturning503Once_whenEventIngested_thenRetryScheduledWithHttp5xxThenDelivered"),
          "default",
          List.of(
              TRANSPORT + "givenHttpStatus_whenSend_thenOutcomeAndErrorCodeMatch",
              TRANSPORT + "givenRedirectResponse_whenSend_thenNotFollowed"));

  private static String examples() {
    return STATUS
        + "givenProblemComponentExamples_whenReproducedOverHttp_thenBodiesMatchDocumentedExamples";
  }

  @Test
  void
      givenEveryDocumentedNon2xxStatus_whenLookingUpProofMap_thenANamedExistingTestMethodProvesIt() {
    // Given
    Map<String, List<String>> documented = documentedErrorStatuses();

    // When
    List<String> unproven =
        documented.keySet().stream()
            .filter(key -> proofsOf(key).isEmpty() && !UNPROVABLE.containsKey(key))
            .sorted()
            .toList();
    List<String> stale =
        PROOFS.keySet().stream().filter(key -> !documented.containsKey(key)).sorted().toList();

    // Then: every documented error status has a proof, and no proof names an undocumented one
    assertThat(documented).hasSizeGreaterThan(100);
    assertThat(unproven).as("documented statuses without a proving test").isEmpty();
    assertThat(stale).as("proofs of statuses the document no longer lists").isEmpty();
  }

  @Test
  void
      givenProofMapEntries_whenResolvingByReflection_thenEveryReferencedTestClassAndMethodExists() {
    // Given: every reference of every map
    Set<String> references = new TreeSet<>(EVERY_API_KEY_OPERATION_PROOFS.values());
    references.addAll(EVERY_CONSOLE_OPERATION_PROOFS.values());
    references.add(UUID_ROUTE_PROOF);
    PROOFS.values().forEach(references::addAll);
    ALTERNATIVE_PROOFS.values().forEach(references::addAll);
    references.addAll(EXAMPLE_PROOFS.values());
    references.addAll(NO_STORE_PROOFS.values());
    Set<String> webhookReferences = new TreeSet<>();
    WEBHOOK_PROOFS.values().forEach(webhookReferences::addAll);

    // When / Then: each names a test method; API proofs run against the application on a port
    for (String reference : references) {
      Class<?> type = testMethodClass(reference);
      assertThat(
              AnnotationSupport.findRepeatableAnnotations(type, ExtendWith.class).stream()
                  .flatMap(extendWith -> Arrays.stream(extendWith.value()))
                  .toList())
          .as("%s records and checks its contract evidence", reference)
          .contains(ContractEvidenceExtension.class);
      SpringBootTest boot = AnnotatedElementUtils.findMergedAnnotation(type, SpringBootTest.class);
      assertThat(boot).as("%s is a Spring Boot test", reference).isNotNull();
      assertThat(boot.webEnvironment())
          .as("%s runs the application on a real port", reference)
          .isEqualTo(SpringBootTest.WebEnvironment.RANDOM_PORT);
    }
    webhookReferences.forEach(this::testMethodClass);
    assertThat(references).hasSizeGreaterThan(50);
  }

  @Test
  void
      givenUnprovableSet_whenCheckingAgainstDocument_thenEveryEntryIsADocumentedStatusWithReason() {
    // Given
    Map<String, List<String>> documented = documentedErrorStatuses();

    // When / Then: an unprovable entry is a documented status with a reason and no proof
    UNPROVABLE.forEach((key, reason) -> {
      assertThat(documented).as(key).containsKey(key);
      assertThat(reason).as(key).isNotBlank();
      assertThat(proofsOf(key)).as("%s is proven, so it is not unprovable", key).isEmpty();
    });
    assertThat(documented.keySet()).containsAll(UNPROVABLE.keySet());
  }

  @Test
  void givenEveryOperation_whenInspectingResponses_then401And413And429AreDocumented() {
    // Given: the machine API's operations (the console's are checked below)
    List<Operation> operations = OpenApiContract.operations(SecurityScheme.API_KEY);

    // When / Then: the statuses of admission, body cap, unexpected faults and the database
    for (Operation operation : operations) {
      Map<?, ?> responses = at(operation.definition(), "responses");
      assertThat(ref(responses, "401")).as("%s", operation).isEqualTo(RESPONSES + "Unauthorized");
      assertThat(ref(responses, "413"))
          .as("%s", operation)
          .isEqualTo(RESPONSES + "PayloadTooLarge");
      assertThat(ref(responses, "429")).as("%s", operation).isEqualTo(RESPONSES + "RateLimited");
      assertThat(ref(responses, "500")).as("%s", operation).isEqualTo(RESPONSES + "InternalError");
      assertThat(ref(responses, "503"))
          .as("%s", operation)
          .isIn(SERVICE_UNAVAILABLE_REF, SIGNING_UNAVAILABLE_REF);
    }
    // Then: the two 503 meanings are distinct components with distinct examples
    assertThat(OpenApiContract.problemExample("ServiceUnavailable").get("detail"))
        .isNotEqualTo(OpenApiContract.problemExample("SigningUnavailable").get("detail"));
    assertThat(operations).hasSize(19);
  }

  @Test
  void givenEveryConsoleOperation_whenInspectingResponses_then401And413And500And503AreDocumented() {
    // Given: the console's operations (step A.2 of docs/AUTH_PLAN.md)
    List<Operation> operations = OpenApiContract.operations(SecurityScheme.CONSOLE_BEARER);

    // When / Then: the console's 401 and 500 components, the shared body cap and database 503
    // (the signing 503 on the mirrors that issue or use a secret, step A.6); the console's 429 is
    // checked below (step A.8)
    for (Operation operation : operations) {
      Map<?, ?> responses = at(operation.definition(), "responses");
      String key = operation.method() + " " + operation.pathTemplate();
      assertThat(ref(responses, "401"))
          .as("%s", operation)
          .isEqualTo(RESPONSES + "ConsoleUnauthorized");
      assertThat(ref(responses, "413"))
          .as("%s", operation)
          .isEqualTo(RESPONSES + "PayloadTooLarge");
      assertThat(ref(responses, "500"))
          .as("%s", operation)
          .isEqualTo(RESPONSES + "ConsoleInternalError");
      assertThat(ref(responses, "503"))
          .as("%s", operation)
          .isEqualTo(
              SIGNING_OPERATIONS.contains(key) ? SIGNING_UNAVAILABLE_REF : SERVICE_UNAVAILABLE_REF);
      assertThat(operation.definition().get("tags"))
          .as("%s", operation)
          .isEqualTo(List.of("console"));
      assertThat(operation.pathTemplate()).startsWith("/v1/console/");
    }
    assertThat(operations).hasSize(40);
    assertThat(at(spec, "components", "securitySchemes", "consoleBearer").get("scheme"))
        .isEqualTo("bearer");
    assertThat(at(spec, "info").get("description").toString())
        .contains("Request paths must be canonical")
        .contains("/v1;x/events");
  }

  @Test
  void givenEveryConsoleOperation_whenInspectingResponses_then429ConsoleRateLimitedDocumented() {
    // Given: the console's operations (step A.8 of docs/AUTH_PLAN.md)
    List<Operation> operations = OpenApiContract.operations(SecurityScheme.CONSOLE_BEARER);

    // When / Then: every one documents the console's 429; only the replay mirror also answers the
    // replay quota's problem, as its alternative
    for (Operation operation : operations) {
      Map<?, ?> responses = at(operation.definition(), "responses");
      String key = operation.method() + " " + operation.pathTemplate();
      assertThat(ref(responses, "429"))
          .as("%s", operation)
          .isEqualTo(RESPONSES + "ConsoleRateLimited");
      assertThat(OpenApiContract.problemAlternatives(operation, "429"))
          .as("%s", operation)
          .isEqualTo(CONSOLE_REPLAY.equals(key) ? List.of("RateLimited") : List.of());
    }
    assertThat(operations).hasSize(40);
    // Then: the component is the console's typed problem with Retry-After and no-store, and no
    // machine operation references it
    Map<?, ?> component = at(spec, "components", "responses", "ConsoleRateLimited");
    assertThat(OpenApiContract.problemExample("ConsoleRateLimited").get("type"))
        .isEqualTo("urn:hookrelay:problem:console-rate-limited");
    assertThat(at(component, "headers", "Retry-After").get("required")).isEqualTo(true);
    assertThat(at(component, "headers", "Cache-Control", "schema").get("const"))
        .isEqualTo("no-store");
    assertThat(machineResponseComponents()).doesNotContain("ConsoleRateLimited");
    assertThat(EVERY_API_KEY_OPERATION_PROOFS.get("429"))
        .isNotEqualTo(EVERY_CONSOLE_OPERATION_PROOFS.get("429"));
    assertThat(at(spec, "info").get(OpenApiContract.INTERNAL_DESCRIPTION).toString())
        .contains("every console operation documents 429")
        .contains("urn:hookrelay:problem:console-rate-limited");
    // Then: the machine API's public description does not describe the console
    assertThat(at(spec, "info").get("description").toString()).doesNotContain("/v1/console");
  }

  // ==================== PUBLIC REFERENCE (developer docs step DD.2) ====================

  /** The operationId form of a machine operation: lower camel case, never the console's prefix. */
  private static final Pattern MACHINE_OPERATION_ID =
      Pattern.compile("(?!console)[a-z]+(?:[A-Z][a-z]+)+");

  @Test
  void givenEveryMachineOperation_whenInspected_thenUniqueOperationIdAndOneDeclaredResourceTag() {
    // Given: the resource tags the document declares besides the console's; the developer
    // documentation site groups and addresses its reference pages by them
    Set<String> declared = new TreeSet<>();
    for (Object tag : (List<?>) spec.get("tags")) {
      String name = object(tag).get("name").toString();
      if (!"console".equals(name)) declared.add(name);
      assertThat(object(tag).get("description")).as("tag %s", name).isInstanceOf(String.class);
    }
    Set<String> operationIds = new HashSet<>();
    for (Operation operation : OpenApiContract.operations()) {
      Object operationId = operation.definition().get("operationId");
      if (operationId != null) {
        assertThat(operationIds.add(operationId.toString())).as("%s unique", operationId).isTrue();
      }
    }
    Set<String> used = new TreeSet<>();
    List<Operation> machine = OpenApiContract.operations(SecurityScheme.API_KEY);

    // When / Then: every machine operation has an operationId of the machine form and exactly one
    // declared resource tag, and every declared resource tag is used
    for (Operation operation : machine) {
      assertThat(operation.definition().get("operationId").toString())
          .as("%s operationId", operation)
          .matches(MACHINE_OPERATION_ID);
      Object tags = operation.definition().get("tags");
      assertThat(tags).as("%s tags", operation).isInstanceOf(List.class);
      assertThat((List<?>) tags).as("%s tags", operation).hasSize(1);
      String tag = ((List<?>) tags).getFirst().toString();
      assertThat(declared).as("%s tag", operation).contains(tag);
      used.add(tag);
    }
    assertThat(machine).hasSize(19);
    assertThat(used).isEqualTo(declared);
  }

  // ==================== CONSOLE MIRRORS (step A.6 of docs/AUTH_PLAN.md) ====================

  /** The console path of a project's resources; a mirror's path continues the twin's below /v1. */
  private static final String CONSOLE_PROJECT = "/v1/console/projects/{projectId}";

  /** Machine operations without a console mirror, each with the reason. */
  private static final Map<String, String> UNMIRRORED =
      Map.of("post /v1/events", "the console has no event ingestion (open question Q-A09)");

  /** Machine operations whose 429 the mirror keeps: the replay quota, shared by both APIs. */
  private static final Set<String> REPLAY_QUOTA_OPERATIONS =
      Set.of("post /v1/deliveries/{deliveryId}/replay");

  /**
   * The response component a mirror references for a status where its twin references the key: the
   * console counterpart (the same problem with the console's headers), or the same component where
   * the console's response carries nothing undocumented.
   */
  private static final Map<String, String> CONSOLE_COUNTERPARTS =
      Map.ofEntries(
          Map.entry("BadRequest", "ConsoleBadRequest"),
          Map.entry("Unauthorized", "ConsoleUnauthorized"),
          Map.entry("NotFound", "ConsoleNotFound"),
          Map.entry("Conflict", "ConsoleConflict"),
          Map.entry("UnsupportedMediaType", "ConsoleUnsupportedMediaType"),
          Map.entry("InternalError", "ConsoleInternalError"),
          Map.entry("PayloadTooLarge", "PayloadTooLarge"),
          Map.entry("ServiceUnavailable", "ServiceUnavailable"),
          Map.entry("SigningUnavailable", "SigningUnavailable"));

  @Test
  void givenMirroredOperations_whenComparedWithTwins_thenSameStatusesDocumentedPlus403() {
    // Given: the machine operations, and every console operation of a project whose path below
    // the project is a machine operation's path below /v1
    Map<String, Operation> machine = new TreeMap<>();
    OpenApiContract.operations(SecurityScheme.API_KEY)
        .forEach(operation ->
            machine.put(operation.method() + " " + operation.pathTemplate(), operation));
    Map<String, Operation> mirrors = new TreeMap<>();
    for (Operation operation : OpenApiContract.operations(SecurityScheme.CONSOLE_BEARER)) {
      if (!operation.pathTemplate().startsWith(CONSOLE_PROJECT + "/")) continue;
      String twin =
          operation.method()
              + " /v1"
              + operation.pathTemplate().substring(CONSOLE_PROJECT.length());
      if (machine.containsKey(twin)) mirrors.put(twin, operation);
    }
    Map<?, ?> projectId = resolve(at(spec, "components", "parameters", "projectId"));
    Set<String> operationIds = new HashSet<>();

    // When / Then: each mirror against its twin
    mirrors.forEach((twinKey, mirror) -> {
      Operation twin = machine.get(twinKey);
      Map<?, ?> twinResponses = at(twin.definition(), "responses");
      Map<?, ?> mirrorResponses = at(mirror.definition(), "responses");
      // Then: the twin's statuses plus 403 (role or email), 404 (the project selector) and the
      // console's own 429 (step A.8), which replaces the project request quota's: console requests
      // are never charged by it; the replay mirror answers the replay quota's 429 as well
      Set<String> expected = new TreeSet<>(twin.statuses());
      expected.add("403");
      expected.add("404");
      expected.add("429");
      assertThat(new TreeSet<>(mirror.statuses())).as("%s", mirror).isEqualTo(expected);
      // Then: the console's credential and tag, and a unique operationId prefixed console
      assertThat(mirror.definition().get("tags")).as("%s", mirror).isEqualTo(List.of("console"));
      Object operationId = mirror.definition().get("operationId");
      assertThat(operationId).as("%s operationId", mirror).isInstanceOf(String.class);
      assertThat(operationId.toString()).as("%s", mirror).matches("console[A-Z][A-Za-z]+");
      assertThat(operationIds.add(operationId.toString())).as("%s", operationId).isTrue();
      // Then: the mirror's operationId is its twin's with the console prefix
      String twinId = twin.definition().get("operationId").toString();
      assertThat(operationId)
          .as("%s operationId", mirror)
          .isEqualTo("console" + Character.toUpperCase(twinId.charAt(0)) + twinId.substring(1));
      // Then: the twin's parameters in the twin's order, with the project selector after the
      // request ID, and the twin's request body
      List<Map<?, ?>> parameters = new ArrayList<>(mirror.parameters());
      assertThat(parameters.get(1)).as("%s projectId", mirror).isEqualTo(projectId);
      parameters.remove(1);
      assertThat(parameters).as("%s parameters", mirror).isEqualTo(twin.parameters());
      assertThat(mirror.definition().get("requestBody"))
          .as("%s requestBody", mirror)
          .isEqualTo(twin.definition().get("requestBody"));
      // Then: every shared status answers the twin's content, or its problem's console
      // counterpart; every 2xx is never stored
      for (String status : twin.statuses()) {
        if (status.equals("429")) continue;
        Map<?, ?> twinResponse = object(twinResponses.get(status));
        Map<?, ?> mirrorResponse = object(mirrorResponses.get(status));
        if (status.startsWith("2")) {
          assertThat(mirrorResponse.get("content"))
              .as("%s %s content", mirror, status)
              .isEqualTo(twinResponse.get("content"));
          assertThat(at(mirrorResponse, "headers", "Cache-Control", "schema").get("const"))
              .as("%s %s", mirror, status)
              .isEqualTo("no-store");
        } else {
          String component = ref(twinResponses, status).substring(RESPONSES.length());
          assertThat(ref(mirrorResponses, status))
              .as("%s %s", mirror, status)
              .isEqualTo(RESPONSES + CONSOLE_COUNTERPARTS.get(component));
        }
      }
      // Then: a read's 403 is the email problem (every role holds the read permissions); a
      // change's is the role problem with the email problem as its alternative; the selector's 404
      // is the console's
      if (mirror.method().equals("get")) {
        assertThat(ref(mirrorResponses, "403"))
            .as("%s", mirror)
            .isEqualTo(RESPONSES + "EmailNotVerified");
      } else {
        assertThat(ref(mirrorResponses, "403"))
            .as("%s", mirror)
            .isEqualTo(RESPONSES + "ConsoleForbidden");
        assertThat(OpenApiContract.problemAlternatives(mirror, "403"))
            .as("%s", mirror)
            .containsExactly("EmailNotVerified");
      }
      assertThat(ref(mirrorResponses, "404"))
          .as("%s", mirror)
          .isEqualTo(RESPONSES + "ConsoleNotFound");
      // Then: the 429 is the console's; the replay quota's problem is the replay mirror's
      // alternative
      assertThat(ref(mirrorResponses, "429"))
          .as("%s", mirror)
          .isEqualTo(RESPONSES + "ConsoleRateLimited");
      assertThat(OpenApiContract.problemAlternatives(mirror, "429"))
          .as("%s", mirror)
          .isEqualTo(
              REPLAY_QUOTA_OPERATIONS.contains(twinKey) ? List.of("RateLimited") : List.of());
    });

    // Then: every machine operation but the listed ones has exactly one mirror, 18 in all
    Set<String> unmirrored = new TreeSet<>(machine.keySet());
    unmirrored.removeAll(mirrors.keySet());
    assertThat(unmirrored).isEqualTo(UNMIRRORED.keySet());
    UNMIRRORED.values().forEach(reason -> assertThat(reason).isNotBlank());
    assertThat(mirrors).hasSize(18);
    assertThat(at(spec, "info").get(OpenApiContract.INTERNAL_DESCRIPTION).toString())
        .contains("console mirror under")
        .contains("not charged by it");
  }

  @Test
  void givenEveryOperationWithRequestBody_whenInspectingResponses_then415IsDocumented() {
    // Given: every operation that reads a request body (PR #48 review, comment 14)
    List<Operation> withBody =
        OpenApiContract.operations().stream().filter(Operation::hasRequestBody).toList();

    // When / Then: another Content-Type is refused with 415 before the handler runs, so each
    // documents it, with the console's headers on a console operation
    for (Operation operation : withBody) {
      Map<?, ?> responses = at(operation.definition(), "responses");
      assertThat(ref(responses, "415"))
          .as("%s", operation)
          .isEqualTo(
              RESPONSES
                  + (operation.scheme() == SecurityScheme.CONSOLE_BEARER
                      ? "ConsoleUnsupportedMediaType"
                      : "UnsupportedMediaType"));
    }
    assertThat(withBody)
        .filteredOn(operation -> operation.scheme() == SecurityScheme.CONSOLE_BEARER)
        .isNotEmpty();
  }

  @Test
  void givenEveryConsoleOperation_whenInspectingResponses_then400IsDocumented() {
    // Given: every console operation reads the Authorization header, whose control characters the
    // HTTP firewall refuses with 400 (PR #48 review, comment 15)
    List<Operation> operations = OpenApiContract.operations(SecurityScheme.CONSOLE_BEARER);

    // When / Then
    for (Operation operation : operations) {
      Map<?, ?> responses = at(operation.definition(), "responses");
      assertThat(ref(responses, "400"))
          .as("%s", operation)
          .isIn(RESPONSES + "ConsoleBadRequest", RESPONSES + "PathRejected");
    }
    assertThat(operations).hasSize(40);
  }

  @Test
  void givenEveryOperationWithUuidPathParameter_whenInspectingResponses_then400IsDocumented() {
    // Given: the machine API's ID routes (the console's, which answer with the console's headers,
    // are checked below; step A.3 of docs/AUTH_PLAN.md)
    List<Operation> idRoutes =
        OpenApiContract.operations(SecurityScheme.API_KEY).stream()
            .filter(Operation::hasUuidPathParameter)
            .toList();
    List<Operation> consoleIdRoutes =
        OpenApiContract.operations(SecurityScheme.CONSOLE_BEARER).stream()
            .filter(Operation::hasUuidPathParameter)
            .toList();

    // When / Then
    for (Operation operation : idRoutes) {
      Map<?, ?> responses = at(operation.definition(), "responses");
      assertThat(ref(responses, "400")).as("%s", operation).isEqualTo(RESPONSES + "BadRequest");
      assertThat(at(responses, "400").get("description").toString())
          .as("%s", operation)
          .containsPattern("(endpointId|deliveryId|eventId)");
    }
    assertThat(idRoutes).hasSize(15);
    for (Operation operation : consoleIdRoutes) {
      Map<?, ?> responses = at(operation.definition(), "responses");
      assertThat(ref(responses, "400"))
          .as("%s", operation)
          .isEqualTo(RESPONSES + "ConsoleBadRequest");
      for (String parameter : operation.pathParameters()) {
        assertThat(at(responses, "400").get("description").toString())
            .as("%s", operation)
            .contains(parameter)
            .contains("not a UUID");
      }
    }
    assertThat(consoleIdRoutes).hasSize(35);
  }

  @Test
  void givenConsoleRoleAndLimitSchemas_whenComparedWithCode_thenValuesMatch() {
    // Given (step A.3 of docs/AUTH_PLAN.md)
    var schemas = at(spec, "components", "schemas");
    var parameters = at(spec, "components", "parameters");

    // When
    Object roles = at(schemas, "MemberRole").get("enum");
    Object actorTypes = at(schemas, "AuditActor", "properties", "type").get("enum");
    var limit = at(parameters, "consoleLimit", "schema");
    var name = at(schemas, "OrganizationNameRequest", "properties", "name");

    // Then: the role spellings, actor types, page sizes and the name limit are the code's
    assertThat(roles).isEqualTo(Arrays.stream(Role.values()).map(Role::databaseValue).toList());
    assertThat(actorTypes)
        .isEqualTo(Arrays.stream(AuditActor.Type.values()).map(Enum::name).toList());
    assertThat(limit.get("maximum")).isEqualTo(PageLimits.MAX_LIMIT);
    assertThat(limit.get("default")).isEqualTo(PageLimits.DEFAULT_LIMIT);
    assertThat(limit.get("minimum")).isEqualTo(1);
    assertThat(name.get("maxLength")).isEqualTo(Organization.MAX_NAME_LENGTH);
    assertThat(at(schemas, "Organization", "properties", "name").get("maxLength"))
        .isEqualTo(Organization.MAX_NAME_LENGTH);
    assertThat(at(schemas, "ConsoleMe", "properties", "memberships").get("maxItems"))
        .isEqualTo(100);
  }

  @Test
  void givenInvitationSchemas_whenComparedWithCode_thenAddressTokenAndStatusMatch() {
    // Given (step A.4 of docs/AUTH_PLAN.md; E3 of docs/EMAIL_PLAN.md)
    var schemas = at(spec, "components", "schemas");

    // When
    var email = at(schemas, "InvitationRequest", "properties", "email");
    var token = at(schemas, "InvitationAcceptRequest", "properties", "token");
    var created = at(schemas, "CreatedInvitation");
    var delivery = at(schemas, "InvitationDelivery");

    // Then: the address limits, the token shape and the derived statuses are the code's; the
    // created invitation carries no link (acceptUrl removed, D-E05) and every listed invitation a
    // delivery of the four documented states
    assertThat(email.get("minLength")).isEqualTo(Invitation.MIN_EMAIL_LENGTH);
    assertThat(email.get("maxLength")).isEqualTo(Invitation.MAX_EMAIL_LENGTH);
    assertThat(at(schemas, "Invitation", "properties", "email").get("maxLength"))
        .isEqualTo(Invitation.MAX_EMAIL_LENGTH);
    assertThat(token.get("pattern")).isEqualTo("^" + InvitationTokens.FORMAT.pattern() + "$");
    assertThat(token.get("minLength"))
        .isEqualTo(InvitationTokens.PREFIX.length() + InvitationTokens.SECRET_LENGTH);
    assertThat(token.get("maxLength")).isEqualTo(token.get("minLength"));
    assertThat(at(schemas, "Invitation", "properties", "status").get("enum"))
        .isEqualTo(Arrays.stream(InvitationStatus.values()).map(Enum::name).toList());
    assertThat(at(created, "properties").keySet().stream().map(Object::toString).toList())
        .containsExactly("invitation");
    assertThat(created.get("required")).isEqualTo(List.of("invitation"));
    assertThat(created.get("additionalProperties")).isEqualTo(false);
    assertThat(at(schemas, "Invitation").get("required").toString()).contains("delivery");
    assertThat(at(delivery, "properties", "status").get("enum"))
        .isEqualTo(InvitationDeliveryResponse.STATUSES);
    assertThat(delivery.get("required")).isEqualTo(List.of("status", "updatedAt"));
    assertThat(delivery.get("additionalProperties")).isEqualTo(false);
  }

  @Test
  void givenProjectAndApiKeySchemas_whenComparedWithCode_thenValuesMatch() {
    // Given (step A.5 of docs/AUTH_PLAN.md)
    var schemas = at(spec, "components", "schemas");

    // When
    var secret = at(schemas, "CreatedApiKey", "properties", "secret");
    String secretExample = secret.get("example").toString();
    String secretPattern = secret.get("pattern").toString();

    // Then: environments, name limits, the list bound and the key's form are the code's
    assertThat(at(schemas, "Environment").get("enum"))
        .isEqualTo(Arrays.stream(Environment.values()).map(Environment::databaseValue).toList());
    for (String name : List.of("Project", "ProjectCreateRequest", "ProjectNameRequest")) {
      assertThat(at(schemas, name, "properties", "name").get("maxLength"))
          .as(name)
          .isEqualTo(Project.MAX_NAME_LENGTH);
    }
    for (String name : List.of("ApiKey", "ApiKeyRequest")) {
      assertThat(at(schemas, name, "properties", "name").get("maxLength"))
          .as(name)
          .isEqualTo(ApiKey.MAX_NAME_LENGTH);
    }
    assertThat(at(schemas, "ProjectList", "properties", "projects").get("maxItems"))
        .isEqualTo(ConsoleProperties.Projects.MAX_PER_ORGANIZATION);
    assertThat(at(schemas, "ApiKey", "properties", "keyPrefix").get("pattern"))
        .isEqualTo("^" + ApiKeyFormat.PREFIX.pattern() + "$");
    assertThat(secretPattern)
        .isEqualTo(
            "^"
                + ApiKeyFormat.LIVE_PREFIX
                + "[A-Za-z0-9]{"
                + ApiKeyGenerator.PREFIX_LENGTH
                + "}_[A-Za-z0-9_-]{"
                + ApiKeyGenerator.SECRET_LENGTH
                + "}$");
    int length =
        ApiKeyFormat.LIVE_PREFIX.length()
            + ApiKeyGenerator.PREFIX_LENGTH
            + 1
            + ApiKeyGenerator.SECRET_LENGTH;
    assertThat(secret.get("minLength")).isEqualTo(length);
    assertThat(secret.get("maxLength")).isEqualTo(length);
    assertThat(secretExample).matches(secretPattern);
    assertThat(ApiKeyFormat.KEY_PATTERN.matcher(secretExample).matches()).isTrue();
    String encoded =
        secretExample.substring(
            ApiKeyFormat.LIVE_PREFIX.length() + ApiKeyGenerator.PREFIX_LENGTH + 1);
    assertThat(Base64.getUrlDecoder().decode(encoded)).hasSize(ApiKeyGenerator.SECRET_BYTES);
  }

  @Test
  void
      givenProblemResponseComponents_whenInspectingExamples_thenStatusMatchesEveryReferencingResponseCode() {
    // Given: every response component with a problem body, and every reference to one
    Map<?, ?> components = at(spec, "components", "responses");
    Map<String, Set<String>> referencedWith = new TreeMap<>();
    for (Map.Entry<String, String> reference : responseReferences()) {
      referencedWith
          .computeIfAbsent(reference.getValue(), name -> new TreeSet<>())
          .add(reference.getKey());
    }

    Set<String> machineComponents = machineResponseComponents();

    // When / Then: each has a five-member example, plus the extension members its schema requires
    // (the organizationIds of AccountDeletionLastOwner, step A.7), whose status every reference
    // uses; a component the machine API references keeps type about:blank, a console-only one may
    // be a typed URN (decision D-A13)
    components.forEach((name, value) -> {
      Map<?, ?> problem = at(value, "content", "application/problem+json");
      Map<?, ?> example = at(problem, "example");
      List<String> members =
          new ArrayList<>(List.of("type", "title", "status", "detail", "timestamp"));
      if (resolve(object(problem.get("schema"))).get("required") instanceof List<?> required) {
        required.stream()
            .map(Object::toString)
            .filter(m -> !members.contains(m))
            .forEach(members::add);
      }
      assertThat(names(example))
          .as("%s example", name)
          .containsExactlyInAnyOrderElementsOf(members);
      if (machineComponents.contains(name.toString())) {
        assertThat(example.get("type")).as("%s", name).isEqualTo("about:blank");
      } else {
        assertThat(example.get("type").toString())
            .as("%s", name)
            .matches("about:blank|urn:hookrelay:problem:[a-z][a-z0-9-]*");
      }
      assertThat(Instant.parse(example.get("timestamp").toString())).as("%s", name).isNotNull();
      assertThat(referencedWith.get(name.toString())).as("references of %s", name).isNotEmpty();
      assertThat(referencedWith.get(name.toString()))
          .as("%s is referenced only with its example's status", name)
          .containsOnly(example.get("status").toString());
      assertThat(EXAMPLE_PROOFS)
          .as("%s example is reproduced by a test", name)
          .containsKey(name.toString());
    });
    assertThat(EXAMPLE_PROOFS.keySet()).containsExactlyInAnyOrderElementsOf(names(components));
  }

  @Test
  void givenSigningSecretExamples_whenDecoded_thenThirtyTwoBytesStandardBase64() {
    // Given: every signingSecret property of the document
    List<Object> examples = new ArrayList<>();
    collect(spec, "signingSecret", examples);

    // When / Then: whsec_ and the padded standard base64 of 32 bytes (D-09)
    assertThat(examples).hasSize(2);
    for (Object value : examples) {
      String example = at(value).get("example").toString();
      assertThat(example).startsWith("whsec_").hasSize(50);
      assertThat(example.substring(6)).matches("[A-Za-z0-9+/]{43}=");
      assertThat(Base64.getDecoder().decode(example.substring(6))).hasSize(32);
    }
  }

  @Test
  void givenUrlAndIdempotencyKeyConstraints_whenComparingWithBoundaryValidation_thenEqual()
      throws Exception {
    // Given
    var schemas = at(spec, "components", "schemas");
    List<Map<?, ?>> urls =
        List.of(
            at(schemas, "CreateEndpointRequest", "properties", "url"),
            at(schemas, "UpdateEndpointRequest", "properties", "url"),
            at(schemas, "WebhookEndpoint", "properties", "url"),
            at(schemas, "CreatedEndpointResult", "properties", "url"),
            at(schemas, "RotateSecretResult", "properties", "url"),
            at(schemas, "Delivery", "properties", "destinationUrl"));
    List<Map<?, ?>> keys =
        List.of(
            header(operation("post", "/v1/events"), "Idempotency-Key"),
            header(operation("post", "/v1/deliveries/{deliveryId}/replay"), "Idempotency-Key"));

    // When
    int sizeLimit =
        EndpointCreateRequest.class.getDeclaredField("url").getAnnotation(Size.class).max();

    // Then: the URL limit is the canonical byte limit, and the request descriptions say bytes
    assertThat(sizeLimit).isEqualTo(EndpointUrls.MAX_URL_BYTES);
    for (Map<?, ?> url : urls) {
      assertThat(url.get("maxLength")).isEqualTo(EndpointUrls.MAX_URL_BYTES);
    }
    for (int index = 0; index < 2; index++) {
      assertThat(urls.get(index).get("description").toString())
          .contains(EndpointUrls.MAX_URL_BYTES + " UTF-8 bytes in canonical form");
    }
    // Then: both Idempotency-Key headers state the boundary's length and alphabet
    for (Map<?, ?> key : keys) {
      Map<?, ?> schema = at(key, "schema");
      assertThat(schema.get("minLength")).isEqualTo(1);
      assertThat(schema.get("maxLength")).isEqualTo(IdempotencyKeys.MAX_LENGTH);
      assertThat(schema.get("pattern")).isEqualTo("^" + IdempotencyKeys.CHARACTERS + "$");
    }
    assertThat(keys.getFirst().get("required")).isEqualTo(false);
    assertThat(keys.getLast().get("required")).isEqualTo(true);
  }

  @Test
  void givenReplayResponseSchema_whenComparingWithDto_thenPropertiesAndRequiredMatch() {
    // Given
    Map<?, ?> schema = at(spec, "components", "schemas", "ReplayResponse");
    List<String> components =
        Arrays.stream(ReplayResponse.class.getRecordComponents())
            .map(RecordComponent::getName)
            .toList();
    var responses =
        at(operation("post", "/v1/deliveries/{deliveryId}/replay").definition(), "responses");

    // When
    List<String> properties = names(at(schema, "properties"));

    // Then: every component is documented and required (none is ever omitted), cycleNumber
    // included (D-12); 202 and 200 share the schema and differ in replayed
    assertThat(properties).containsExactlyInAnyOrderElementsOf(components);
    assertThat((List<?>) schema.get("required"))
        .map(Object::toString)
        .containsExactlyInAnyOrderElementsOf(components);
    assertThat(properties).contains("cycleNumber").doesNotContain("newCycleNumber");
    assertThat(at(responses, "202").get("description").toString()).contains("replayed true");
    assertThat(at(responses, "200").get("description").toString()).contains("replayed false");
    assertThat(at(responses, "409").get("description").toString())
        .contains("not DEAD_LETTERED", "disabled", "different reason");
    assertThat(at(responses, "429").get("description").toString()).contains("replay quota");
    assertThat(at(responses, "400").get("description").toString()).contains("160 characters");
  }

  @Test
  void givenWebhooksObject_whenComparingHeaderNames_thenMatchesDeliveryWorkerHeaderConstants() {
    // Given
    Map<?, ?> delivered = at(spec, "webhooks", "eventDelivered", "post");

    // When
    List<Map<?, ?>> headers =
        ((List<?>) delivered.get("parameters"))
            .stream()
                .map(this::object)
                .filter(parameter -> "header".equals(parameter.get("in")))
                .toList();

    // Then: exactly the signing headers the worker sends, each required
    assertThat(headers.stream().map(header -> header.get("name").toString()).toList())
        .containsExactlyElementsOf(WebhookHeaders.ALL);
    headers.forEach(header -> assertThat(header.get("required")).isEqualTo(true));
    assertThat(at(headers.getFirst(), "schema").get("format")).isEqualTo("uuid");
    // (the guide is docs/receiving-webhooks.md; the description names it without the path,
    // because the developer documentation site publishes it, step DD.2)
    assertThat(delivered.get("description").toString())
        .contains("the receiver guide", "300 seconds");
    // Then: the receiver-response semantics are documented and proven on the transport
    assertThat(names(at(delivered, "responses")))
        .containsExactlyInAnyOrderElementsOf(WEBHOOK_PROOFS.keySet());
  }

  @Test
  void givenWebhook2xxResponse_whenDescribed_thenStatesTheReadStopsAtTheCapAndNoBodyIsDecoded() {
    // Given: the transport's response-body cap, in KiB (WebhookTransportPropertiesTest keeps the
    // packaged application.yml equal to this default)
    long capKib =
        new WebhookTransportProperties(null, null, null, 0, 0, 0).maxResponseBodyBytes() / 1024;

    // When
    String description =
        at(spec, "webhooks", "eventDelivered", "post", "responses", "2XX")
            .get("description")
            .toString()
            .replaceAll("\\s+", " ");

    // Then: the cap is the transport's, reading stops there, the body is never decoded or stored,
    // and nothing says it is kept or read to its end (the text said "kept as a diagnostic
    // preview", then "discards the rest as it reads" while closing drained a long body)
    assertThat(description)
        .contains("holds at most the first " + capKib + " KiB in memory until the attempt ends")
        .contains("stops reading after " + capKib + " KiB")
        .contains("stores none of it")
        .contains("no Accept-Encoding header")
        .contains("never decoded")
        .doesNotContainIgnoringCase("discards")
        .doesNotContainIgnoringCase("preview")
        .doesNotContainIgnoringCase("kept");
  }

  @Test
  void givenWebhookDescription_whenRead_thenStatesTheUserAgentConnectionCloseAndHeadLimits() {
    // When
    String description =
        at(spec, "webhooks", "eventDelivered", "post")
            .get("description")
            .toString()
            .replaceAll("\\s+", " ");

    // Then: the values are the transport's own, the limits are those of the response head, a
    // refused head is not read in part, and a chunked body's lines and trailers fail the body read
    assertThat(description)
        .contains("User-Agent: " + SsrfSafeWebhookTransport.USER_AGENT)
        .contains("Connection: close")
        .contains("accepts a response head")
        .contains(
            "at most " + SsrfSafeWebhookTransport.MAX_RESPONSE_HEADER_FIELDS + " header fields")
        .contains("at most " + SsrfSafeWebhookTransport.MAX_RESPONSE_LINE_BYTES + " bytes")
        .contains("TRANSPORT_FAILURE")
        .contains("trailer fields")
        .contains("RESPONSE_READ_FAILED")
        .doesNotContain("reads at most");
    // Then: the TRANSPORT_FAILURE row of the error-code table names both lines the limit covers
    assertThat(at(spec, "components", "schemas", "DeliveryErrorCode").get("description").toString())
        .contains("a longer status or header line than the webhook allows");
  }

  @ParameterizedTest
  @ValueSource(strings = {"408", "429", "5XX"})
  void givenRetriedWebhookResponse_whenDescribed_thenRetryAfterCountsEvenWhenTheBodyIsNotRead(
      String status) {
    // When
    String description =
        at(spec, "webhooks", "eventDelivered", "post", "responses", status)
            .get("description")
            .toString()
            .replaceAll("\\s+", " ");

    // Then: the hint of the headers is kept when the body read fails or outlasts the deadline
    assertThat(description).contains("also when the response body cannot be read");
  }

  @Test
  void givenWebhooksBodySchema_whenComparingProperties_thenMatchesFanoutEnvelopeKeys() {
    // Given: a body encoded exactly as fan-out encodes it
    byte[] body =
        FanoutBodyCodec.encode(
            JsonMapper.builder().build(),
            UUID.randomUUID(),
            "order.created",
            Instant.parse("2026-12-03T10:15:30Z"),
            "{\"amount\": 10.00}");
    Map<?, ?> schema =
        resolve(
            at(
                spec,
                "webhooks",
                "eventDelivered",
                "post",
                "requestBody",
                "content",
                "application/json",
                "schema"));

    // When
    Set<String> keys = Set.copyOf(JsonMapper.builder().build().readTree(body).propertyNames());

    // Then
    assertThat(names(at(schema, "properties"))).containsExactlyInAnyOrderElementsOf(keys);
    assertThat((List<?>) schema.get("required"))
        .map(Object::toString)
        .containsExactlyInAnyOrderElementsOf(keys);
    assertThat(schema.get("additionalProperties")).isEqualTo(false);
  }

  @Test
  void givenEveryResponseObject_whenInspected_thenHoldsOnlyResponseObjectFields() {
    // Given: response objects of operations, webhooks, unmatched requests and components; a
    // YAML flow mapping cut at an unquoted comma would add stray keys here
    List<Map<?, ?>> responses = new ArrayList<>();
    OpenApiContract.operations()
        .forEach(operation ->
            at(operation.definition(), "responses")
                .values()
                .forEach(value -> responses.add(object(value))));
    at(spec, "webhooks", "eventDelivered", "post", "responses")
        .values()
        .forEach(value -> responses.add(object(value)));
    at(spec, OpenApiContract.UNMATCHED, "responses")
        .values()
        .forEach(value -> responses.add(object(value)));
    at(spec, "components", "responses").values().forEach(value -> responses.add(object(value)));

    // When / Then
    for (Map<?, ?> response : responses) {
      assertThat(names(response))
          .as("%s", response)
          .allMatch(
              Set.of("$ref", "summary", "description", "headers", "content", "links")::contains);
      assertThat(resolve(response).get("description"))
          .as("%s", response)
          .isInstanceOf(String.class);
    }
  }

  @Test
  void givenEveryOperation_whenInspectingParameters_thenRequestIdParameterAccepted() {
    // Given
    List<Operation> operations = OpenApiContract.operations();

    // When / Then
    for (Operation operation : operations) {
      List<Object> parameters = List.copyOf((List<?>) operation.definition().get("parameters"));
      assertThat(parameters)
          .as("%s", operation)
          .contains(Map.of("$ref", "#/components/parameters/RequestId"));
    }
    assertThat(at(spec, "info").get("version")).isEqualTo("0.2.0");
  }

  // ==================== POSTMAN COVERAGE (R7.3) ====================

  private static final Path POSTMAN = Path.of("../postman");
  private static final String API_COLLECTION = "HookRelay%20API.postman_collection.json";
  private static final String SMOKE_COLLECTION =
      "HookRelay%20Smoke%20Tests.postman_collection.json";
  private static final String READ_ONLY_COLLECTION =
      "HookRelay%20Read-only%20Smoke.postman_collection.json";
  private static final Pattern ASSERTED_STATUS =
      Pattern.compile("pm\\.response\\.to\\.have\\.status\\((\\d{3})\\)");

  @Test
  void givenApiCollection_whenMappingRequestUrls_thenEveryDocumentedOperationHasAtLeastOneRequest()
      throws Exception {
    // Given
    List<CollectionRequest> requests = collectionRequests(API_COLLECTION);

    // When: the machine API's operations; console routes are BFF only (step A.2 of
    // docs/AUTH_PLAN.md) and not part of the API collection
    Set<String> uncovered = new TreeSet<>();
    for (Operation operation : OpenApiContract.operations(SecurityScheme.API_KEY)) {
      if (requests.stream().noneMatch(request -> request.matches(operation))) {
        uncovered.add(operation.method() + " " + operation.pathTemplate());
      }
    }

    // Then
    assertThat(OpenApiContract.operations(SecurityScheme.API_KEY)).hasSize(19);
    assertThat(uncovered)
        .as("documented operations without a request in " + API_COLLECTION)
        .isEmpty();
  }

  @ParameterizedTest
  @ValueSource(strings = {API_COLLECTION, SMOKE_COLLECTION, READ_ONLY_COLLECTION})
  void givenCollection_whenReadingAssertedStatuses_thenEachIsDocumentedForItsOperation(
      String collection) throws Exception {
    // Given
    List<CollectionRequest> requests =
        collectionRequests(collection).stream().filter(CollectionRequest::isApiRequest).toList();

    // When
    List<String> problems = new ArrayList<>();
    for (CollectionRequest request : requests) {
      List<Operation> matching =
          OpenApiContract.operations().stream().filter(request::matches).toList();
      if (matching.size() != 1) {
        problems.add(request.name() + ": matches " + matching.size() + " operations");
        continue;
      }
      for (String status : request.assertedStatuses()) {
        if (!matching.getFirst().statuses().contains(status)) {
          problems.add(request.name() + ": asserts undocumented " + status);
        }
      }
    }

    // Then
    assertThat(requests).isNotEmpty();
    assertThat(problems).as("collection requests against docs/openapi.yaml").isEmpty();
  }

  /**
   * One request of a Postman collection (Phase 3 Step 10: the collections cover every implemented
   * HTTP API): its name, method, URL and test scripts. A path segment that is a Postman variable, a
   * UUID or any other literal matches the operation's path parameter.
   */
  private record CollectionRequest(String name, String method, String url, String tests) {

    boolean isApiRequest() {
      return url.startsWith("{{base_url}}/");
    }

    String path() {
      String path = url.substring(url.indexOf("}}") + 2);
      int query = path.indexOf('?');
      return query < 0 ? path : path.substring(0, query);
    }

    boolean matches(Operation operation) {
      if (!isApiRequest() || !method.equalsIgnoreCase(operation.method())) return false;
      String template =
          Pattern.quote(operation.pathTemplate()).replaceAll("\\{[^}]+}", "\\\\E[^/]+\\\\Q");
      return path().matches(template);
    }

    List<String> assertedStatuses() {
      List<String> statuses = new ArrayList<>();
      var matcher = ASSERTED_STATUS.matcher(tests);
      while (matcher.find()) statuses.add(matcher.group(1));
      return statuses;
    }
  }

  private static List<CollectionRequest> collectionRequests(String collection) throws Exception {
    JsonNode root =
        JsonMapper.builder().build().readTree(Files.readString(POSTMAN.resolve(collection)));
    List<CollectionRequest> requests = new ArrayList<>();
    collectRequests(root.get("item"), requests);
    return requests;
  }

  private static void collectRequests(JsonNode items, List<CollectionRequest> requests) {
    for (JsonNode item : items) {
      if (item.has("item")) {
        collectRequests(item.get("item"), requests);
        continue;
      }
      JsonNode request = item.get("request");
      JsonNode url = request.get("url");
      StringBuilder tests = new StringBuilder();
      for (JsonNode event : item.path("event")) {
        if (!"test".equals(event.path("listen").asString())) continue;
        for (JsonNode line : event.path("script").path("exec")) {
          tests.append(line.asString()).append('\n');
        }
      }
      requests.add(
          new CollectionRequest(
              item.get("name").asString(),
              request.get("method").asString(),
              url.isString() ? url.asString() : url.get("raw").asString(),
              tests.toString()));
    }
  }

  // ==================== PROOF MAP HELPERS ====================

  private static final String RESPONSES = "#/components/responses/";

  /**
   * What each API proof must assert through {@code OpenApiContract} when it runs, test reference to
   * evidence keys ({@code ContractEvidence}): its operation-specific statuses, the every-operation
   * status on every operation that documents it, the UUID-route 400 on every operation with a UUID
   * path parameter, its no-store 2xx responses and its problem examples. {@link
   * ContractEvidenceExtension} checks it after each test class (CodeRabbit PR #35, M8). The webhook
   * proofs are transport tests and assert the receiver semantics directly, so they are not part of
   * it.
   */
  static Map<String, Set<String>> requiredEvidence() {
    Map<String, Set<String>> required = new TreeMap<>();
    PROOFS.forEach((key, tests) ->
        tests.forEach(test -> required.computeIfAbsent(test, ignored -> new TreeSet<>()).add(key)));
    for (Operation operation : OpenApiContract.operations()) {
      everyOperationProofs(operation)
          .forEach((status, test) -> {
            if (operation.statuses().contains(status)) {
              required.computeIfAbsent(test, ignored -> new TreeSet<>()).add(operation.key(status));
            }
          });
      if (operation.scheme() == SecurityScheme.API_KEY
          && operation.hasUuidPathParameter()
          && operation.statuses().contains("400")) {
        required
            .computeIfAbsent(UUID_ROUTE_PROOF, ignored -> new TreeSet<>())
            .add(operation.key("400"));
      }
    }
    NO_STORE_PROOFS.forEach(
        (key, test) -> required.computeIfAbsent(test, ignored -> new TreeSet<>()).add(key));
    EXAMPLE_PROOFS.forEach((component, test) ->
        required.computeIfAbsent(test, ignored -> new TreeSet<>()).add("example " + component));
    ALTERNATIVE_PROOFS.forEach((key, tests) ->
        tests.forEach(test -> required.computeIfAbsent(test, ignored -> new TreeSet<>()).add(key)));
    return required;
  }

  /** Every documented non-2xx status: proof-map key to the documented response keys. */
  private Map<String, List<String>> documentedErrorStatuses() {
    Map<String, List<String>> keys = new TreeMap<>();
    for (Operation operation : OpenApiContract.operations()) {
      for (String status : operation.statuses()) {
        if (!status.startsWith("2")) keys.put(operation.key(status), List.of(status));
      }
    }
    for (Object status : at(spec, OpenApiContract.UNMATCHED, "responses").keySet()) {
      keys.put(OpenApiContract.UNMATCHED + " " + status, List.of(status.toString()));
    }
    return keys;
  }

  /** The proofs of a key: the every-operation, UUID-route and operation-specific ones. */
  private List<String> proofsOf(String key) {
    List<String> proofs = new ArrayList<>(PROOFS.getOrDefault(key, List.of()));
    String status = key.substring(key.lastIndexOf(' ') + 1);
    String operationKey = key.substring(0, key.lastIndexOf(' '));
    for (Operation operation : OpenApiContract.operations()) {
      if (!(operation.method() + " " + operation.pathTemplate()).equals(operationKey)) continue;
      Map<String, String> everyOperation = everyOperationProofs(operation);
      if (everyOperation.containsKey(status)) proofs.add(everyOperation.get(status));
      if ("400".equals(status)
          && operation.scheme() == SecurityScheme.API_KEY
          && operation.hasUuidPathParameter()) proofs.add(UUID_ROUTE_PROOF);
    }
    return proofs;
  }

  /** Loads the class of {@code Class#method} and asserts the method is a JUnit test. */
  private Class<?> testMethodClass(String reference) {
    String[] parts = reference.split("#");
    assertThat(parts).as(reference).hasSize(2);
    Class<?> type;
    try {
      type = Class.forName(parts[0]);
    } catch (ClassNotFoundException missing) {
      throw new AssertionError("Proof class does not exist: " + reference, missing);
    }
    assertThat(
            Arrays.stream(type.getDeclaredMethods())
                .filter(method -> method.getName().equals(parts[1]))
                .anyMatch(method ->
                    method.isAnnotationPresent(Test.class)
                        || method.isAnnotationPresent(ParameterizedTest.class)))
        .as("%s is a test method", reference)
        .isTrue();
    return type;
  }

  /** The response components the machine API (API-key operations and unmatched requests) uses. */
  private Set<String> machineResponseComponents() {
    Set<String> names = new TreeSet<>();
    List<Map<?, ?>> responseMaps = new ArrayList<>();
    OpenApiContract.operations(SecurityScheme.API_KEY)
        .forEach(operation -> responseMaps.add(at(operation.definition(), "responses")));
    responseMaps.add(at(spec, OpenApiContract.UNMATCHED, "responses"));
    for (Map<?, ?> responses : responseMaps) {
      responses
          .values()
          .forEach(value -> {
            Object reference = object(value).get("$ref");
            if (reference != null && reference.toString().startsWith(RESPONSES)) {
              names.add(reference.toString().substring(RESPONSES.length()));
            }
          });
    }
    return names;
  }

  /** Every {@code (status, component)} of a response reference to {@code components.responses}. */
  private List<Map.Entry<String, String>> responseReferences() {
    List<Map.Entry<String, String>> references = new ArrayList<>();
    List<Map<?, ?>> responseMaps = new ArrayList<>();
    for (Operation operation : OpenApiContract.operations()) {
      responseMaps.add(at(operation.definition(), "responses"));
      for (String status : operation.statuses()) {
        OpenApiContract.problemAlternatives(operation, status)
            .forEach(name -> references.add(Map.entry(status, name)));
      }
    }
    responseMaps.add(at(spec, OpenApiContract.UNMATCHED, "responses"));
    for (Map<?, ?> responses : responseMaps) {
      responses.forEach((code, value) -> {
        Object reference = object(value).get("$ref");
        if (reference != null && reference.toString().startsWith(RESPONSES)) {
          references.add(
              Map.entry(code.toString(), reference.toString().substring(RESPONSES.length())));
        }
      });
    }
    return references;
  }

  private static String ref(Map<?, ?> responses, String status) {
    Object response = responses.get(status);
    return response instanceof Map<?, ?> map && map.get("$ref") != null
        ? map.get("$ref").toString()
        : null;
  }

  private static Operation operation(String method, String path) {
    return OpenApiContract.operations().stream()
        .filter(
            operation -> operation.method().equals(method) && operation.pathTemplate().equals(path))
        .findFirst()
        .orElseThrow();
  }

  private static Map<?, ?> header(Operation operation, String name) {
    return operation.parameters().stream()
        .filter(
            parameter -> "header".equals(parameter.get("in")) && name.equals(parameter.get("name")))
        .findFirst()
        .orElseThrow();
  }

  /** Every value of a {@code property} key anywhere in the document. */
  private void collect(Object node, String property, List<Object> found) {
    if (node instanceof Map<?, ?> map) {
      map.forEach((key, value) -> {
        if (property.equals(key)) found.add(value);
        collect(value, property, found);
      });
    } else if (node instanceof List<?> list) {
      list.forEach(item -> collect(item, property, found));
    }
  }

  @Test
  void allReferencesResolveAndSchemasUseOpenApi31Nullability() {
    inspect(spec);
  }

  private void inspect(Object node) {
    if (node instanceof Map<?, ?> map) {
      assertThat(map.containsKey("nullable")).isFalse();
      if (map.containsKey("$ref")) assertThat(resolve(map)).isNotEmpty();
      map.values().forEach(this::inspect);
    } else if (node instanceof List<?> list) list.forEach(this::inspect);
  }

  private Map<?, ?> resolve(Map<?, ?> node) {
    if (!node.containsKey("$ref")) return node;
    String reference = node.get("$ref").toString();
    assertThat(reference).startsWith("#/");
    return at(spec, reference.substring(2).split("/"));
  }
}
