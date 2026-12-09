package com.hookrelay.contract;

import static org.assertj.core.api.Assertions.assertThat;

import com.hookrelay.common.metrics.HookRelayMeters;
import com.hookrelay.delivery.domain.DeliveryErrorCodes;
import com.hookrelay.delivery.domain.FanoutRejection;
import com.hookrelay.delivery.transport.TransportException;
import com.hookrelay.security.ssrf.SsrfValidationException;
import java.io.IOException;
import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.net.SocketTimeoutException;
import java.net.UnknownHostException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeoutException;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import javax.net.ssl.SSLException;
import javax.net.ssl.SSLHandshakeException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.constructor.SafeConstructor;

/**
 * Keeps the error-code table of {@code components.schemas.DeliveryErrorCode} in {@code
 * docs/openapi.yaml} in step with the codes the backend writes to {@code
 * delivery_attempts.error_code} and {@code deliveries.last_error_code} (maintainer decision Q-D7 of
 * the dashboard design). The backend's set is {@link HookRelayMeters#ERROR_CODES}, the bounded
 * vocabulary of every code the transport, the worker and the store write, without the fan-out
 * reasons that never reach a delivery; {@code HookRelayMetersTest} pins that vocabulary against the
 * code constants. The table must list exactly that set, so a code added to the backend without a
 * documented meaning, or a documented code the backend cannot emit, fails the build.
 *
 * <p>The schema stays an open string: a JSON Schema {@code enum} would make an added code a
 * breaking response change, so clients are told to accept unknown codes instead.
 */
class DeliveryErrorCodeContractTest {

  private static final Path DOCUMENT = Path.of("../docs/openapi.yaml");

  /** The schema component both error-code fields reference. */
  private static final String COMPONENT = "DeliveryErrorCode";

  /** The values of the error-code table's {@code Retried} column. */
  private static final Set<String> RETRIED_VALUES = Set.of("yes", "no", "status", "final");

  /** The values of the error-code table's {@code Fields} column. */
  private static final Set<String> FIELD_VALUES = Set.of("attempt, delivery", "delivery");

  /**
   * Codes of the vocabulary that never reach a delivery column: fan-out rejection reasons recorded
   * in {@code fanout_rejections} and metrics only.
   */
  private static final Set<String> FAN_OUT_ONLY_CODES =
      Set.of(FanoutRejection.Reason.INVARIANT_FAILURE.name(), "FANOUT_CONTAINER_FAILURE");

  /** A table row: {@code | `CODE` | fields | retried | meaning |}. */
  private static final Pattern ROW =
      Pattern.compile("^\\| `([A-Z0-9_]{1,80})` \\| ([a-z, ]+) \\| ([a-z]+) \\| (\\S.*\\S) \\|$");

  private Map<?, ?> spec;

  @BeforeEach
  void parseContract() throws IOException {
    var options = new LoaderOptions();
    options.setAllowDuplicateKeys(false);
    try (var input = Files.newInputStream(DOCUMENT)) {
      spec = object(new Yaml(new SafeConstructor(options)).load(input));
    }
  }

  // ==================== CODE LIST TESTS ====================

  @Test
  void givenErrorCodeTable_whenComparedWithBackendVocabulary_thenListsExactlyTheEmittableCodes() {
    // Given: every code the backend can write to an attempt or a delivery
    Set<String> emittable = new TreeSet<>(HookRelayMeters.ERROR_CODES);
    emittable.removeAll(FAN_OUT_ONLY_CODES);

    // When
    Set<String> documented = new TreeSet<>(documentedRows().keySet());

    // Then: nothing missing, nothing the backend cannot emit
    assertThat(HookRelayMeters.ERROR_CODES)
        .as("the fan-out-only exclusions are still vocabulary codes")
        .containsAll(FAN_OUT_ONLY_CODES);
    assertThat(documented)
        .as("components.schemas.%s lists the backend's delivery error codes", COMPONENT)
        .containsExactlyElementsOf(emittable);
  }

  @ParameterizedTest(name = "{0}")
  @ValueSource(classes = {DeliveryErrorCodes.class, TransportException.class})
  void givenCodeConstants_whenComparedWithErrorCodeTable_thenEveryConstantIsDocumented(
      Class<?> constants) throws IllegalAccessException {
    // Given
    Set<String> codes = stringConstants(constants);

    // When
    Set<String> documented = documentedRows().keySet();

    // Then
    assertThat(codes).isNotEmpty();
    assertThat(documented).containsAll(codes);
  }

  @ParameterizedTest(name = "{index}: {0}")
  @MethodSource("transportFailures")
  void givenTransportFailure_whenClassified_thenItsCodeIsDocumentedWithItsRetryability(
      String code, TransportException failure) {
    // Given
    Map<String, Row> documented = documentedRows();

    // When
    Row row = documented.get(code);

    // Then: a permanent transport failure dead-letters at once, any other one is retried
    assertThat(row).as("%s is documented", code).isNotNull();
    assertThat(row.fields()).isEqualTo("attempt, delivery");
    assertThat(row.retried()).isEqualTo(failure.isPermanent() ? "no" : "yes");
  }

  // ==================== SCHEMA SHAPE TESTS ====================

  @Test
  void givenErrorCodeComponent_whenContractRead_thenOpenBoundedStringThatAcceptsUnknownCodes() {
    // Given
    Map<?, ?> component = at(spec, "components", "schemas", COMPONENT);

    // When
    String description = component.get("description").toString().replaceAll("\\s+", " ");

    // Then: no enum, const or pattern tightens the response contract
    assertThat(component.get("type")).isEqualTo("string");
    assertThat(component.get("maxLength")).isEqualTo(80);
    assertThat(keys(component)).doesNotContain("enum", "const", "pattern");
    assertThat(description).contains("clients must accept, and display as is, a code they do not");
  }

  @ParameterizedTest(name = "{0}.{1}")
  @MethodSource("errorCodeFields")
  void givenErrorCodeField_whenContractRead_thenReferencesTheSharedComponent(
      String schema, String property) {
    // Given
    Map<?, ?> field = at(spec, "components", "schemas", schema, "properties", property);

    // When
    Object reference = field.get("$ref");

    // Then
    assertThat(reference).isEqualTo("#/components/schemas/" + COMPONENT);
    assertThat(keys(field)).doesNotContain("type", "enum", "maxLength");
    assertThat(field.get("description")).asString().isNotBlank();
  }

  @Test
  void givenErrorCodeTable_whenRowsRead_thenEveryRowIsWellFormedAndUnique() {
    // Given
    String description = at(spec, "components", "schemas", COMPONENT).get("description").toString();

    // When
    var codes = new HashSet<String>();
    var rows =
        description.lines().filter(line -> line.startsWith("| `")).map(ROW::matcher).toList();

    // Then: a malformed row fails here instead of being skipped by documentedRows()
    assertThat(rows).isNotEmpty().allSatisfy(row -> assertThat(row.matches()).isTrue());
    assertThat(rows)
        .allSatisfy(row -> {
          assertThat(codes.add(row.group(1))).as("%s listed once", row.group(1)).isTrue();
          assertThat(FIELD_VALUES).contains(row.group(2));
          assertThat(RETRIED_VALUES).contains(row.group(3));
        });
  }

  // ==================== HELPERS ====================

  /** One documented code: the fields it appears in and its retry behaviour. */
  private record Row(String fields, String retried) {}

  static Stream<Arguments> transportFailures() {
    return Stream.concat(
            Stream.of(
                    new SsrfValidationException("private address"),
                    new SSLHandshakeException("handshake_failure"),
                    new SSLException("unrecognized SSL message"),
                    new SocketTimeoutException("read timed out"),
                    resolverFailure(new InterruptedException()),
                    resolverFailure(new TimeoutException()),
                    resolverFailure(new RejectedExecutionException()),
                    new UnknownHostException("nxdomain"),
                    new IOException("connection reset"))
                .map(cause -> TransportException.classify("send", cause)),
            Stream.of(TransportException.deadlineExceeded("deadline", null)))
        .map(failure -> Arguments.of(failure.failureCategory(), failure));
  }

  static Stream<Arguments> errorCodeFields() {
    return Stream.of(
        Arguments.of("Delivery", "lastErrorCode"), Arguments.of("DeliveryAttempt", "errorCode"));
  }

  private Map<String, Row> documentedRows() {
    String description = at(spec, "components", "schemas", COMPONENT).get("description").toString();
    Map<String, Row> rows = new LinkedHashMap<>();
    description
        .lines()
        .map(ROW::matcher)
        .filter(Matcher::matches)
        .forEach(row -> rows.put(row.group(1), new Row(row.group(2), row.group(3))));
    return rows;
  }

  private static Set<String> stringConstants(Class<?> type) throws IllegalAccessException {
    Set<String> values = new TreeSet<>();
    for (Field field : type.getFields()) {
      int modifiers = field.getModifiers();
      if (Modifier.isStatic(modifiers)
          && Modifier.isFinal(modifiers)
          && field.getType() == String.class) {
        values.add((String) field.get(null));
      }
    }
    return values;
  }

  private static UnknownHostException resolverFailure(Throwable cause) {
    UnknownHostException failure = new UnknownHostException("resolver");
    failure.initCause(cause);
    return failure;
  }

  private static List<String> keys(Map<?, ?> node) {
    return node.keySet().stream().map(Object::toString).toList();
  }

  private static Map<?, ?> object(Object value) {
    assertThat(value).isInstanceOf(Map.class);
    return (Map<?, ?>) value;
  }

  private static Map<?, ?> at(Object value, String... path) {
    for (String key : path) value = object(value).get(key);
    return object(value);
  }
}
