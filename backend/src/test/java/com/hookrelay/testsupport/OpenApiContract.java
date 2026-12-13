package com.hookrelay.testsupport;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.fail;

import com.hookrelay.testsupport.http.RawHttpResponse;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.net.URLDecoder;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;
import java.util.regex.Pattern;
import org.springframework.http.InvalidMediaTypeException;
import org.springframework.http.MediaType;
import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.constructor.SafeConstructor;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * The forward half of the API contract (remediation step R7.2, AGENTS.md section 11): every status
 * an HTTP test asserts must be one {@code docs/openapi.yaml} documents for that operation, and the
 * real response must carry what the document says about it.
 *
 * <p>{@link #expect(HttpResponse, int)} and its overloads assert the status and then check the
 * response against the documented response object of that operation and status:
 *
 * <ul>
 *   <li>the operation exists and documents the status (or its {@code 4XX}/{@code 5XX} range);
 *   <li>every documented header marked {@code required} is present, and every documented header
 *       that is present matches its schema ({@code const}, {@code enum}, integer bounds, {@code
 *       pattern}); {@code X-Request-Id} ({@code components.headers.RequestId}) is checked on every
 *       response, as the document states it is on every response;
 *   <li>a contract header ({@link #CONTRACT_HEADERS}) the application sends is documented for that
 *       response, so an emitted {@code Cache-Control}, {@code Retry-After} or challenge cannot go
 *       undocumented;
 *   <li>the media type is a documented one (type and subtype compared case-insensitively,
 *       parameters such as {@code charset} allowed); a problem body has the required {@code
 *       Problem} members, only documented members, the response's status, and the {@code type} and
 *       {@code title} of the documented example; a JSON body has the schema's JSON type (an object
 *       or an array), the schema's required top-level members and no undocumented one; a response
 *       documented without content has an empty body. Every body except a {@code HEAD} response's
 *       is checked: a {@link HttpResponse} must be read as {@code String} or {@code byte[]}.
 * </ul>
 *
 * <p>One status of an operation may answer with more than one problem type (step A.4 of {@code
 * docs/AUTH_PLAN.md}): the response references the first component, and the operation's {@value
 * #PROBLEM_ALTERNATIVES} extension lists the other components for that status. A problem body whose
 * {@code type} is not the referenced component's is checked, headers and content alike, against the
 * listed component whose example has its {@code type}; with none, the referenced component's check
 * fails as before. Such an assertion also records {@code "<method> <pathTemplate> <status>
 * <component>"}.
 *
 * <p>A request-target that is not canonical as admission defines it ({@code AdmissionPath}: an
 * empty, {@code .} or {@code ..} segment, also percent-encoded, a malformed escape, or an encoded
 * separator or control character) matches no operation, whatever the templates would accept; a
 * canonical target with an invalid parameter value ({@code /v1/endpoints/not-a-uuid}) matches its
 * operation, which documents the {@code 400}.
 *
 * <p>A {@code HEAD} request is checked against the {@code GET} operation of its path, which serves
 * it without a body (RFC 9110 section 9.3.2). A request that matches no documented operation
 * (another path or method, {@code HEAD} on a path without {@code GET}, {@code OPTIONS}, a
 * non-canonical target) is checked with {@link #expectUnmatched} against the root extension {@value
 * #UNMATCHED}. The reverse half, every documented status proven by a named test, is {@code
 * OpenApiContractTest}. Every assertion that passes records its proof-map key for the running test
 * in {@link ContractEvidence}, so the proof map is checked against what each test really asserted.
 * The document is parsed once per JVM.
 */
public final class OpenApiContract {

  /** Root extension holding the responses to requests that match no operation. */
  public static final String UNMATCHED = "x-unmatched-requests";

  /**
   * Operation extension: status to the names of the other response components (problem types) the
   * status may answer with, besides the one the response references.
   */
  public static final String PROBLEM_ALTERNATIVES = "x-problem-alternatives";

  /**
   * Info extension: the part of the API description for HookRelay's own developers (the console
   * API, the contract tests and the change notes). {@code info.description} is the machine API's
   * public text, which the developer documentation site publishes; this extension continues it and
   * is never published (step DD.2 of docs/DEVELOPER_DOCS_PLAN.md).
   */
  public static final String INTERNAL_DESCRIPTION = "x-internal-description";

  /**
   * Response headers whose presence is part of the contract: when the application sends one, the
   * documented response must declare it.
   */
  public static final Set<String> CONTRACT_HEADERS =
      Set.of(
          "Cache-Control",
          "Retry-After",
          "WWW-Authenticate",
          "Idempotent-Replayed",
          "Allow",
          "Accept");

  private static final Path DOCUMENT_PATH = Path.of("../docs/openapi.yaml");
  private static final String PROBLEM_JSON = "application/problem+json";
  private static final String JSON = "application/json";
  private static final String REQUEST_ID = "X-Request-Id";
  private static final Set<String> METHODS =
      Set.of("get", "put", "post", "delete", "options", "head", "patch", "trace");
  private static final JsonMapper MAPPER = JsonMapper.builder().build();

  private OpenApiContract() {}

  // ==================== DOCUMENT ====================

  /** The parsed document, shared by every caller; never modify it. */
  public static Map<?, ?> document() {
    return Holder.DOCUMENT;
  }

  /**
   * The credential an operation accepts: its {@code security} requirement in {@code
   * docs/openapi.yaml} (step A.2 of {@code docs/AUTH_PLAN.md}).
   */
  public enum SecurityScheme {
    /** {@code ProjectApiKey}: the machine API's {@code X-Api-Key}. */
    API_KEY("ProjectApiKey"),
    /** {@code consoleBearer}: a Keycloak access token on a console route. */
    CONSOLE_BEARER("consoleBearer"),
    /** {@code security: []}: no credential (the Razorpay webhook of BILLING_PLAN step B.5). */
    NONE(null);

    private final String name;

    SecurityScheme(String name) {
      this.name = name;
    }

    /** The scheme of an operation object; an operation must declare exactly one. */
    static SecurityScheme of(Map<?, ?> operation) {
      Object declared = operation.get("security");
      assertThat(declared).as("operation declares security").isInstanceOf(List.class);
      List<?> requirements = (List<?>) declared;
      if (requirements.isEmpty()) {
        return NONE;
      }
      assertThat(requirements).as("one security requirement").hasSize(1);
      Set<?> names = map(requirements.getFirst()).keySet();
      for (SecurityScheme scheme : values()) {
        if (scheme.name != null && names.equals(Set.of(scheme.name))) {
          return scheme;
        }
      }
      return fail("unknown security requirement %s", requirements);
    }
  }

  /** The documented operations that accept {@code scheme}, in document order. */
  public static List<Operation> operations(SecurityScheme scheme) {
    return operations().stream().filter(operation -> operation.scheme() == scheme).toList();
  }

  /** Every documented operation, in document order. */
  public static List<Operation> operations() {
    List<Operation> operations = new ArrayList<>();
    map(document().get("paths"))
        .forEach((path, item) ->
            map(item)
                .forEach((method, operation) -> {
                  if (METHODS.contains(method.toString())) {
                    operations.add(new Operation(method.toString(), path.toString()));
                  }
                }));
    return List.copyOf(operations);
  }

  /** The node a {@code $ref} points to, or {@code node} itself when it is no reference. */
  public static Map<?, ?> resolve(Map<?, ?> node) {
    Map<?, ?> current = node;
    for (int depth = 0; current.containsKey("$ref"); depth++) {
      assertThat(depth).as("reference chain of %s", node).isLessThan(8);
      String reference = current.get("$ref").toString();
      assertThat(reference).as("only local references").startsWith("#/");
      Object target = document();
      for (String key : reference.substring(2).split("/")) {
        target = map(target).get(key);
        assertThat(target).as("reference %s", reference).isNotNull();
      }
      current = map(target);
    }
    return current;
  }

  /**
   * A documented operation.
   *
   * @param method the lower-case HTTP method, as the document's key
   * @param pathTemplate the path template, for example {@code /v1/endpoints/{endpointId}}
   */
  public record Operation(String method, String pathTemplate) {

    /** The proof-map key of a status: {@code "<method> <pathTemplate> <status>"}. */
    public String key(String status) {
      return method + " " + pathTemplate + " " + status;
    }

    /** The operation object. */
    public Map<?, ?> definition() {
      return map(map(map(document().get("paths")).get(pathTemplate)).get(method));
    }

    /** The credential the operation accepts. */
    public SecurityScheme scheme() {
      return SecurityScheme.of(definition());
    }

    /** The documented response keys, for example {@code 200} and {@code 4XX}. */
    public List<String> statuses() {
      return map(definition().get("responses")).keySet().stream().map(Object::toString).toList();
    }

    /** The resolved parameters of the operation. */
    public List<Map<?, ?>> parameters() {
      Object declared = definition().get("parameters");
      if (declared == null) return List.of();
      List<Map<?, ?>> parameters = new ArrayList<>();
      for (Object parameter : (List<?>) declared) parameters.add(resolve(map(parameter)));
      return parameters;
    }

    /** Whether a path parameter is a UUID ({@code format: uuid}). */
    public boolean uuidPathParameter(String name) {
      return parameters().stream()
          .filter(parameter -> "path".equals(parameter.get("in")))
          .filter(parameter -> name.equals(parameter.get("name")))
          .anyMatch(parameter -> "uuid".equals(map(parameter.get("schema")).get("format")));
    }

    /** Whether any path parameter is a UUID. */
    public boolean hasUuidPathParameter() {
      return pathParameters().stream().anyMatch(this::uuidPathParameter);
    }

    /** The names of the template's path parameters, in order. */
    public List<String> pathParameters() {
      List<String> names = new ArrayList<>();
      var matcher = Pattern.compile("\\{([^}]+)}").matcher(pathTemplate);
      while (matcher.find()) names.add(matcher.group(1));
      return names;
    }

    /** Whether the operation declares a request body. */
    public boolean hasRequestBody() {
      return definition().containsKey("requestBody");
    }

    /** The template with every path parameter replaced by {@code valueOf.apply(name)}. */
    public String path(Function<String, String> valueOf) {
      String path = pathTemplate;
      for (String name : pathParameters()) {
        path = path.replace("{" + name + "}", valueOf.apply(name));
      }
      return path;
    }

    /** The upper-case HTTP method. */
    public String httpMethod() {
      return method.toUpperCase(Locale.ROOT);
    }

    @Override
    public String toString() {
      return httpMethod() + " " + pathTemplate;
    }
  }

  // ==================== DOCUMENTED OPERATIONS ====================

  /**
   * Asserts the status of a response to a documented operation, which is found from the request the
   * response belongs to; see the class description for what is checked.
   */
  public static void expect(HttpResponse<?> response, int status) {
    String method = response.request().method();
    String path = response.request().uri().getRawPath();
    assertCanonical(path);
    List<Operation> matching =
        operations().stream()
            .filter(operation -> operation.httpMethod().equals(documentedMethod(method)))
            .filter(operation -> template(operation.pathTemplate()).matcher(path).matches())
            .toList();
    if (matching.size() != 1) {
      fail(
          "%s %s matches %s documented operations (%s); use expectUnmatched for a request that"
              + " matches no operation",
          method, path, matching.size(), matching);
    }
    check(observed(response), matching.getFirst(), status);
  }

  /**
   * Asserts the status of a response to {@code method pathTemplate} of an application served at the
   * root; see the class description.
   */
  public static void expect(
      HttpResponse<?> response, String method, String pathTemplate, int status) {
    expect(response, "", method, pathTemplate, status);
  }

  /**
   * As {@link #expect(HttpResponse, String, String, int)} for an application served under the
   * servlet context path {@code contextPath} (for example {@code /relay}; empty for the root): the
   * request path must be exactly the context path followed by a path the template matches.
   */
  public static void expect(
      HttpResponse<?> response,
      String contextPath,
      String method,
      String pathTemplate,
      int status) {
    assertThat(response.request().method()).as("request method").isEqualToIgnoringCase(method);
    String path = withinContext(response.request().uri().getRawPath(), contextPath);
    assertCanonical(path);
    assertThat(template(pathTemplate).matcher(path).matches())
        .as("request path %s (context %s) matches template %s", path, contextPath, pathTemplate)
        .isTrue();
    check(observed(response), operation(documentedMethod(method), pathTemplate), status);
  }

  /** Asserts the status of a raw response to {@code method pathTemplate}. */
  public static void expect(
      RawHttpResponse response, String method, String pathTemplate, int status) {
    check(observed(response, method), operation(documentedMethod(method), pathTemplate), status);
  }

  // ==================== REQUESTS THAT MATCH NO OPERATION ====================

  /**
   * Asserts the status of a response to a request that matches no documented operation and checks
   * it against {@value #UNMATCHED}.
   *
   * @param path the request path without the servlet context path
   */
  public static void expectUnmatched(
      HttpResponse<?> response, String method, String path, int status) {
    assertNoOperation(method, path);
    checkUnmatched(observed(response), status);
  }

  /** Raw-response form of {@link #expectUnmatched(HttpResponse, String, String, int)}. */
  public static void expectUnmatched(
      RawHttpResponse response, String method, String path, int status) {
    assertNoOperation(method, path);
    checkUnmatched(observed(response, method), status);
  }

  /**
   * Asserts the status of a request-target the servlet container refuses before the application
   * runs (encoded separator, NUL, malformed escape): only the status is the application's contract,
   * so only the status is checked, against {@value #UNMATCHED}.
   */
  public static void expectContainerRejection(RawHttpResponse response, int status) {
    assertThat(response.status()).as(response.bodyAsString()).isEqualTo(status);
    assertThat(unmatchedResponses().containsKey(Integer.toString(status)))
        .as("%s documents %s", UNMATCHED, status)
        .isTrue();
    ContractEvidence.record(UNMATCHED + " " + status);
  }

  // ==================== EXAMPLES ====================

  /**
   * Asserts that a problem body equals the documented example of {@code components.responses
   * .<component>} in {@code type}, {@code title}, {@code status} and {@code detail}; the timestamp
   * must be an instant.
   */
  public static void expectExample(HttpResponse<?> response, String component) {
    checkExample(observed(response), component);
  }

  /** Raw-response form of {@link #expectExample(HttpResponse, String)}. */
  public static void expectExample(RawHttpResponse response, String component) {
    checkExample(observed(response, "GET"), component);
  }

  /** The {@code application/problem+json} example of a response component. */
  public static Map<?, ?> problemExample(String component) {
    Map<?, ?> response =
        map(map(map(document().get("components")).get("responses")).get(component));
    return map(map(map(response.get("content")).get(PROBLEM_JSON)).get("example"));
  }

  // ==================== CHECKS ====================

  /** What a check needs from either response type. */
  private record Observed(
      String request, int status, Function<String, Optional<String>> header, String body) {}

  private static Observed observed(HttpResponse<?> response) {
    String request = response.request().method() + " " + response.request().uri();
    return new Observed(
        request,
        response.statusCode(),
        name -> response.headers().firstValue(name),
        "HEAD".equals(response.request().method()) ? null : text(request, response.body()));
  }

  /** The body as text; a HEAD response has none, every other body must be checked. */
  private static String text(String request, Object body) {
    if (body instanceof String text) return text;
    if (body instanceof byte[] bytes) return new String(bytes, StandardCharsets.UTF_8);
    return fail(
        "%s: a %s body cannot be checked against docs/openapi.yaml; read it as String or byte[]",
        request, body == null ? "null" : body.getClass().getName());
  }

  private static Observed observed(RawHttpResponse response, String method) {
    return new Observed(
        method + " (raw)",
        response.status(),
        response::header,
        "HEAD".equalsIgnoreCase(method) ? null : response.bodyAsString());
  }

  private static Operation operation(String method, String pathTemplate) {
    Operation operation = new Operation(method.toLowerCase(Locale.ROOT), pathTemplate);
    Map<?, ?> item =
        map(document().get("paths")).get(pathTemplate) instanceof Map<?, ?> found
            ? found
            : Map.of();
    assertThat(item.get(operation.method()))
        .as("docs/openapi.yaml documents the operation %s", operation)
        .isInstanceOf(Map.class);
    return operation;
  }

  private static void check(Observed observed, Operation operation, int status) {
    assertThat(observed.status())
        .as("%s for %s -> %s", observed.request(), operation, observed.body())
        .isEqualTo(status);
    Map<?, ?> responses = map(operation.definition().get("responses"));
    String key = documentedKey(responses, status);
    if (key == null) {
      fail(
          "%s answered %s, which docs/openapi.yaml does not document for %s (documented: %s)",
          observed.request(), status, operation, responses.keySet());
    }
    Map<?, ?> documented = resolve(map(responses.get(key)));
    Optional<String> alternative = alternative(observed, operation, key, documented);
    if (alternative.isPresent()) {
      checkResponse(
          observed,
          responseComponent(alternative.get()),
          operation + " (" + PROBLEM_ALTERNATIVES + " " + alternative.get() + ")");
      ContractEvidence.record(operation.key(key) + " " + alternative.get());
    } else {
      checkResponse(observed, documented, operation.toString());
    }
    ContractEvidence.record(operation.key(key));
  }

  /**
   * The component names an operation's {@value #PROBLEM_ALTERNATIVES} lists for {@code status}, or
   * an empty list.
   */
  public static List<String> problemAlternatives(Operation operation, String status) {
    if (!(operation.definition().get(PROBLEM_ALTERNATIVES) instanceof Map<?, ?> alternatives)) {
      return List.of();
    }
    if (!(alternatives.get(status) instanceof List<?> names)) {
      return List.of();
    }
    return names.stream().map(Object::toString).toList();
  }

  /**
   * The listed alternative whose example has the problem body's {@code type}, when that is not the
   * referenced response's own example type.
   */
  private static Optional<String> alternative(
      Observed observed, Operation operation, String status, Map<?, ?> documented) {
    List<String> names = problemAlternatives(operation, status);
    if (names.isEmpty() || observed.body() == null || observed.body().isBlank()) {
      return Optional.empty();
    }
    JsonNode body;
    try {
      body = MAPPER.readTree(observed.body());
    } catch (JacksonException notJson) {
      return Optional.empty();
    }
    String type = body.path("type").asString();
    if (type.equals(exampleType(documented))) {
      return Optional.empty();
    }
    return names.stream()
        .filter(name -> type.equals(exampleType(responseComponent(name))))
        .findFirst();
  }

  /** The {@code type} of a response's problem example, or null when it has none. */
  private static Object exampleType(Map<?, ?> response) {
    if (response.get("content") instanceof Map<?, ?> content
        && content.get(PROBLEM_JSON) instanceof Map<?, ?> media
        && media.get("example") instanceof Map<?, ?> example) {
      return example.get("type");
    }
    return null;
  }

  /** The response component {@code components.responses.<name>}. */
  private static Map<?, ?> responseComponent(String name) {
    Object component = map(map(document().get("components")).get("responses")).get(name);
    assertThat(component).as("components.responses.%s", name).isInstanceOf(Map.class);
    return map(component);
  }

  private static void checkUnmatched(Observed observed, int status) {
    assertThat(observed.status())
        .as("%s -> %s", observed.request(), observed.body())
        .isEqualTo(status);
    String key = documentedKey(unmatchedResponses(), status);
    if (key == null) {
      fail(
          "%s answered %s, which %s does not document (documented: %s)",
          observed.request(), status, UNMATCHED, unmatchedResponses().keySet());
    }
    checkResponse(observed, resolve(map(unmatchedResponses().get(key))), UNMATCHED);
    ContractEvidence.record(UNMATCHED + " " + key);
  }

  private static Map<?, ?> unmatchedResponses() {
    return map(map(document().get(UNMATCHED)).get("responses"));
  }

  /** The response key documenting {@code status}: the status itself or its range, or null. */
  private static String documentedKey(Map<?, ?> responses, int status) {
    for (String key : List.of(Integer.toString(status), (status / 100) + "XX")) {
      if (responses.get(key) instanceof Map<?, ?>) return key;
    }
    return null;
  }

  private static void checkResponse(Observed observed, Map<?, ?> response, String context) {
    String what = observed.request() + " " + observed.status() + " (" + context + ")";
    Map<String, Map<?, ?>> headers = new LinkedHashMap<>();
    if (response.get("headers") instanceof Map<?, ?> declared) {
      declared.forEach((name, header) -> headers.put(name.toString(), resolve(map(header))));
    }
    headers.putIfAbsent(REQUEST_ID, requestIdHeader());
    headers.forEach((name, header) -> checkHeader(observed, what, name, header));
    for (String contractHeader : CONTRACT_HEADERS) {
      if (observed.header().apply(contractHeader).isPresent()) {
        assertThat(headers.keySet().stream().anyMatch(contractHeader::equalsIgnoreCase))
            .as(
                "%s sends %s: %s, which docs/openapi.yaml does not declare for this response",
                what, contractHeader, observed.header().apply(contractHeader).orElseThrow())
            .isTrue();
      }
    }
    checkContent(observed, what, response);
  }

  private static Map<?, ?> requestIdHeader() {
    return map(map(map(document().get("components")).get("headers")).get("RequestId"));
  }

  private static void checkHeader(Observed observed, String what, String name, Map<?, ?> header) {
    Optional<String> actual = observed.header().apply(name);
    if (Boolean.TRUE.equals(header.get("required"))) {
      assertThat(actual).as("%s: required header %s", what, name).isPresent();
    }
    if (actual.isEmpty() || !(header.get("schema") instanceof Map<?, ?> declared)) return;
    Map<?, ?> schema = resolve(declared);
    String value = actual.get();
    if (schema.containsKey("const")) {
      assertThat(value).as("%s: header %s", what, name).isEqualTo(schema.get("const").toString());
    }
    if (schema.get("enum") instanceof List<?> values) {
      assertThat(values.stream().map(Object::toString))
          .as("%s: header %s", what, name)
          .contains(value);
    }
    if (schema.get("pattern") instanceof String pattern) {
      assertThat(value).as("%s: header %s", what, name).containsPattern(pattern);
    }
    if ("boolean".equals(schema.get("type"))) {
      assertThat(value).as("%s: header %s", what, name).isIn("true", "false");
    }
    if ("integer".equals(schema.get("type"))) {
      assertThat(value).as("%s: header %s", what, name).matches("-?[0-9]+");
      long number = Long.parseLong(value);
      if (schema.get("minimum") instanceof Number minimum) {
        assertThat(number)
            .as("%s: header %s", what, name)
            .isGreaterThanOrEqualTo(minimum.longValue());
      }
      if (schema.get("maximum") instanceof Number maximum) {
        assertThat(number).as("%s: header %s", what, name).isLessThanOrEqualTo(maximum.longValue());
      }
    }
  }

  private static void checkContent(Observed observed, String what, Map<?, ?> response) {
    if (observed.body() == null) return;
    Map<?, ?> content = response.get("content") instanceof Map<?, ?> declared ? declared : Map.of();
    if (content.isEmpty()) {
      assertThat(observed.body()).as("%s is documented without content", what).isEmpty();
      return;
    }
    String contentType = observed.header().apply("Content-Type").orElse("");
    MediaType actual = mediaType(what, contentType);
    String mediaType =
        content.keySet().stream()
            .map(Object::toString)
            .filter(documented -> MediaType.parseMediaType(documented).equalsTypeAndSubtype(actual))
            .findFirst()
            .orElse(null);
    assertThat(mediaType)
        .as("%s: Content-Type %s is one of %s", what, contentType, content.keySet())
        .isNotNull();
    Map<?, ?> media = map(content.get(mediaType));
    if (!(media.get("schema") instanceof Map<?, ?> declared)) return;
    Map<?, ?> schema = resolve(declared);
    JsonNode body = MAPPER.readTree(observed.body());
    if ("object".equals(schema.get("type")) || schema.containsKey("properties")) {
      assertThat(body.isObject()).as("%s: %s is a JSON object", what, observed.body()).isTrue();
    }
    if ("array".equals(schema.get("type"))) {
      assertThat(body.isArray()).as("%s: %s is a JSON array", what, observed.body()).isTrue();
    }
    if (schema.get("properties") instanceof Map<?, ?> properties) {
      Set<String> members = Set.copyOf(body.propertyNames());
      assertThat(properties.keySet().stream().map(Object::toString).toList())
          .as("%s: every member of %s is documented", what, observed.body())
          .containsAll(members);
      if (schema.get("required") instanceof List<?> required) {
        assertThat(members)
            .as("%s: required members of %s", what, observed.body())
            .containsAll(required.stream().map(Object::toString).toList());
      }
    }
    if (PROBLEM_JSON.equals(mediaType)) {
      assertThat(body.path("status").asInt())
          .as("%s: problem status", what)
          .isEqualTo(observed.status());
      if (media.get("example") instanceof Map<?, ?> example) {
        assertThat(body.path("type").asString())
            .as("%s: problem type", what)
            .isEqualTo(example.get("type"));
        assertThat(body.path("title").asString())
            .as("%s: problem title", what)
            .isEqualTo(example.get("title"));
      }
    }
  }

  private static void checkExample(Observed observed, String component) {
    Map<?, ?> example = problemExample(component);
    JsonNode body = MAPPER.readTree(observed.body());
    String what = observed.request() + " as the example of " + component;
    assertThat(body.path("type").asString()).as(what).isEqualTo(example.get("type"));
    assertThat(body.path("title").asString()).as(what).isEqualTo(example.get("title"));
    assertThat(body.path("status").asInt()).as(what).isEqualTo(example.get("status"));
    assertThat(body.path("detail").asString()).as(what).isEqualTo(example.get("detail"));
    assertThat(Instant.parse(body.path("timestamp").asString())).as(what).isNotNull();
    assertThat(Instant.parse(example.get("timestamp").toString())).as(component).isNotNull();
    ContractEvidence.record("example " + component);
  }

  /** The parsed {@code Content-Type} of a response with a body; a missing or invalid one fails. */
  private static MediaType mediaType(String what, String contentType) {
    assertThat(contentType).as("%s: Content-Type", what).isNotBlank();
    try {
      return MediaType.parseMediaType(contentType);
    } catch (InvalidMediaTypeException invalid) {
      return fail("%s: Content-Type %s is not a media type", what, contentType);
    }
  }

  private static void assertNoOperation(String method, String path) {
    if (!canonical(path)) return;
    List<Operation> matching =
        operations().stream()
            .filter(operation -> operation.httpMethod().equalsIgnoreCase(documentedMethod(method)))
            .filter(operation -> template(operation.pathTemplate()).matcher(path).matches())
            .toList();
    assertThat(matching)
        .as("%s %s matches a documented operation; use expect instead", method, path)
        .isEmpty();
  }

  /** Fails for a request-target that no operation can match; see the class description. */
  private static void assertCanonical(String path) {
    assertThat(canonical(path))
        .as(
            "%s is not a canonical request-target, so it matches no operation; use"
                + " expectUnmatched",
            path)
        .isTrue();
  }

  /**
   * Whether {@code rawPath} is canonical as admission defines it ({@code AdmissionPath}, ADR-016):
   * no empty segment (a trailing slash excepted), no {@code .} or {@code ..} segment after
   * percent-decoding, no malformed escape, and no decoded {@code /}, {@code \} or ISO control
   * character. {@code ;parameters} are ignored, but a segment holding only them is empty.
   */
  static boolean canonical(String rawPath) {
    if (!rawPath.startsWith("/")) return false;
    if (firewallRejects(rawPath)) return false;
    String[] segments = rawPath.substring(1).split("/", -1);
    for (int index = 0; index < segments.length; index++) {
      String segment = segments[index];
      boolean trailingSlash = index == segments.length - 1 && segment.isEmpty();
      int parameters = segment.indexOf(';');
      String value;
      try {
        value =
            URLDecoder.decode(
                (parameters < 0 ? segment : segment.substring(0, parameters)).replace("+", "%2B"),
                StandardCharsets.UTF_8);
      } catch (IllegalArgumentException malformed) {
        return false;
      }
      if (value.isEmpty() && !trailingSlash) return false;
      if (".".equals(value) || "..".equals(value)) return false;
      if (value.chars().anyMatch(c -> c == '/' || c == '\\' || Character.isISOControl(c))) {
        return false;
      }
    }
    return true;
  }

  /**
   * Whether Spring Security's {@code StrictHttpFirewall} refuses the raw request-target although
   * admission resolves it (decision D-A16, step A.2 of {@code docs/AUTH_PLAN.md}): a {@code ;}
   * anywhere, an encoded {@code %}, {@code .} or {@code ;}, or a decoded line or paragraph
   * separator. Such a target is answered 400 and matches no operation.
   */
  private static boolean firewallRejects(String rawPath) {
    String lower = rawPath.toLowerCase(Locale.ROOT);
    if (lower.contains(";")
        || lower.contains("%25")
        || lower.contains("%2e")
        || lower.contains("%3b")) {
      return true;
    }
    try {
      String decoded = URLDecoder.decode(rawPath.replace("+", "%2B"), StandardCharsets.UTF_8);
      return decoded.indexOf('\u2028') >= 0 || decoded.indexOf('\u2029') >= 0;
    } catch (IllegalArgumentException malformed) {
      return true;
    }
  }

  /** The request path within the application served under {@code contextPath}. */
  private static String withinContext(String rawPath, String contextPath) {
    assertThat(contextPath).as("context path").matches("(/[^/]+)*");
    assertThat(rawPath).as("request path in context %s", contextPath).startsWith(contextPath + "/");
    return rawPath.substring(contextPath.length());
  }

  /**
   * The method of the operation that serves {@code method}: Spring MVC answers {@code HEAD} with
   * the {@code GET} handler of the path, without the body; every other method is its own.
   */
  private static String documentedMethod(String method) {
    return "HEAD".equalsIgnoreCase(method) ? "GET" : method.toUpperCase(Locale.ROOT);
  }

  private static Pattern template(String pathTemplate) {
    StringBuilder regex = new StringBuilder();
    var matcher = Pattern.compile("\\{[^}]+}").matcher(pathTemplate);
    int end = 0;
    while (matcher.find()) {
      regex.append(Pattern.quote(pathTemplate.substring(end, matcher.start()))).append("[^/]+");
      end = matcher.end();
    }
    regex.append(Pattern.quote(pathTemplate.substring(end)));
    return Pattern.compile(regex.toString());
  }

  private static Map<?, ?> map(Object value) {
    assertThat(value).isInstanceOf(Map.class);
    return (Map<?, ?>) value;
  }

  /** Parses the document once, on first use; duplicate keys are rejected. */
  private static final class Holder {
    private static final Map<?, ?> DOCUMENT = load();

    private static Map<?, ?> load() {
      LoaderOptions options = new LoaderOptions();
      options.setAllowDuplicateKeys(false);
      try (InputStream input = Files.newInputStream(DOCUMENT_PATH)) {
        return map(new Yaml(new SafeConstructor(options)).load(input));
      } catch (IOException exception) {
        throw new UncheckedIOException("Cannot read " + DOCUMENT_PATH.toAbsolutePath(), exception);
      }
    }
  }
}
