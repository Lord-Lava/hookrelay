package com.hookrelay.contract;

import static org.assertj.core.api.Assertions.assertThat;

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
import com.hookrelay.event.api.AcceptedEventResponse;
import com.hookrelay.event.api.EventController;
import com.hookrelay.event.api.EventResponse;
import jakarta.validation.constraints.Size;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.core.annotation.AnnotatedElementUtils;
import org.springframework.web.bind.annotation.RequestMapping;
import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.constructor.SafeConstructor;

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
 */
class OpenApiContractTest {
  private static final String SERVICE_UNAVAILABLE_REF = "#/components/responses/ServiceUnavailable";
  private static final String SIGNING_UNAVAILABLE_REF = "#/components/responses/SigningUnavailable";

  /** The operations that need the signing key and document its 503 (remediation step R7.2). */
  private static final Set<String> SIGNING_OPERATIONS =
      Set.of(
          "post /v1/endpoints",
          "post /v1/endpoints/{endpointId}/rotate-secret",
          "post /v1/deliveries/{deliveryId}/replay");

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
            EventController.class)) {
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
            Map.entry("Event", EventResponse.class))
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

    // Then
    assertThat(operations).hasSize(19);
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
    Object deliveryStatus = at(schemas, "Delivery", "properties", "status").get("enum");
    Object statusFilter =
        at(spec, "components", "parameters", "deliveryStatus", "schema").get("enum");
    Object terminalStatus =
        at(schemas, "DeliveryCycle", "properties", "terminalStatus").get("enum");
    Object outcome = at(schemas, "DeliveryAttempt", "properties", "outcome").get("enum");

    // Then: the same values in the same order
    assertThat(deliveryStatus).isEqualTo(statuses);
    assertThat(statusFilter).isEqualTo(statuses);
    assertThat(terminalStatus).isEqualTo(terminal);
    assertThat(outcome).isEqualTo(outcomes);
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
    // Then: only the event carries data, with no-store; deliveries carry destinationUrl but no
    // lease, replay or secret field
    assertThat(
            at(
                    spec,
                    "paths",
                    "/v1/events/{eventId}",
                    "get",
                    "responses",
                    "200",
                    "headers",
                    "Cache-Control",
                    "schema")
                .get("const"))
        .isEqualTo("no-store");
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
