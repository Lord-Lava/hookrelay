package com.hookrelay.event.application;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.math.BigDecimal;
import java.util.List;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.boot.jackson.autoconfigure.JacksonAutoConfiguration;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.core.env.PropertySource;
import org.springframework.core.io.ClassPathResource;
import tools.jackson.core.StreamWriteFeature;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.cfg.JsonNodeFeature;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.DecimalNode;
import tools.jackson.databind.node.DoubleNode;

/**
 * Known-answer forms of JSON numbers under the application's mapper (remediation step R5.5, audit
 * M-19). The idempotency fingerprint is {@code sha256(eventType + "\n" + canonicalJson)}, so these
 * forms decide which retries replay and which conflict. The mapper is the one Spring Boot's {@link
 * JacksonAutoConfiguration} builds from the packaged {@code application.yml}; no database or broker
 * is involved.
 */
class CanonicalNumberFormTest {

  private final ApplicationContextRunner jackson =
      new ApplicationContextRunner()
          .withConfiguration(AutoConfigurations.of(JacksonAutoConfiguration.class))
          .withInitializer(context ->
              packagedApplicationYml()
                  .forEach(context.getEnvironment().getPropertySources()::addFirst));

  // ==================== FEATURE SELECTION TESTS ====================

  @ParameterizedTest(name = "{displayName} [{0}]")
  @MethodSource("mappers")
  void givenMapperFeatures_whenReadTreeFloat_thenNodeTypeDecided(
      String description, JsonMapper mapper, Class<? extends JsonNode> expected) {
    // When
    JsonNode node = mapper.readTree("1.10");

    // Then
    assertThat(node).as(description).isExactlyInstanceOf(expected);
  }

  static Stream<Arguments> mappers() {
    return Stream.of(
        Arguments.of("Jackson 3.1.7 defaults", JsonMapper.builder().build(), DoubleNode.class),
        Arguments.of(
            "DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS (the configured key)",
            JsonMapper.builder().enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS).build(),
            DecimalNode.class),
        Arguments.of(
            "JsonNodeFeature.USE_BIG_DECIMAL_FOR_FLOATS",
            JsonMapper.builder().enable(JsonNodeFeature.USE_BIG_DECIMAL_FOR_FLOATS).build(),
            DecimalNode.class),
        Arguments.of(
            "an explicit JsonNodeFeature wins over the DeserializationFeature",
            JsonMapper.builder()
                .enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)
                .disable(JsonNodeFeature.USE_BIG_DECIMAL_FOR_FLOATS)
                .build(),
            DoubleNode.class));
  }

  @Test
  void givenPackagedApplicationYml_whenJacksonAutoConfigured_thenFloatsReadAsExactBigDecimals() {
    jackson.run(context -> {
      // Given
      JsonMapper mapper = context.getBean(JsonMapper.class);

      // When
      JsonNode node = mapper.readTree("{\"rate\":1234567890.123456789012345,\"price\":1.10}");

      // Then: exact values, trailing zeros kept, BigDecimal written in its own notation
      assertThat(node.get("rate")).isInstanceOf(DecimalNode.class);
      assertThat(node.get("rate").decimalValue())
          .isEqualTo(new BigDecimal("1234567890.123456789012345"));
      assertThat(node.get("price").decimalValue().scale()).isEqualTo(2);
      assertThat(mapper.isEnabled(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)).isTrue();
      assertThat(
              mapper
                  .deserializationConfig()
                  .getDatatypeFeatures()
                  .isEnabled(JsonNodeFeature.STRIP_TRAILING_BIGDECIMAL_ZEROES))
          .isFalse();
      assertThat(mapper.isEnabled(StreamWriteFeature.WRITE_BIGDECIMAL_AS_PLAIN)).isFalse();
      assertThat(mapper.tokenStreamFactory().streamReadConstraints().getMaxNumberLength())
          .isEqualTo(1000);
    });
  }

  // ==================== KNOWN-ANSWER TESTS ====================

  /**
   * {@code canonical} is the form this build fingerprints; {@code legacy} the form builds before
   * remediation step R5.5 fingerprinted (doubles). Where they differ, an idempotent retry that
   * straddles the deployment returns 409 once (a one-time pre-beta change, ruling X-16).
   */
  @ParameterizedTest(name = "{displayName} [{0}]")
  @CsvSource(
      delimiter = '|',
      value = {
        "1.10                       | 1.10                       | 1.1",
        "1e2                        | 1E+2                       | 100.0",
        "0.1                        | 0.1                        | 0.1",
        "1E+300                     | 1E+300                     | 1.0E300",
        "0.0000001                  | 1E-7                       | 1.0E-7",
        "100                        | 100                        | 100",
        "-0.0                       | 0.0                        | -0.0",
        "2.5                        | 2.5                        | 2.5",
        "1234567890.123456789012345 | 1234567890.123456789012345 | 1.2345678901234567E9"
      })
  void givenFloatLiteralSpellings_whenCanonicalized_thenKnownAnswerForms(
      String literal, String canonical, String legacy) {
    jackson.run(context -> {
      // Given
      JsonMapper mapper = context.getBean(JsonMapper.class);
      String data = "{\"v\":" + literal + "}";

      // When
      String current = mapper.writeValueAsString(mapper.readTree(data));
      String previous =
          JsonMapper.builder()
              .build()
              .writeValueAsString(JsonMapper.builder().build().readTree(data));

      // Then
      assertThat(current).isEqualTo("{\"v\":" + canonical + "}");
      assertThat(previous).isEqualTo("{\"v\":" + legacy + "}");
    });
  }

  private static List<PropertySource<?>> packagedApplicationYml() {
    try {
      return new YamlPropertySourceLoader()
          .load("packaged-application-yml", new ClassPathResource("application.yml"));
    } catch (IOException exception) {
      throw new UncheckedIOException(exception);
    }
  }
}
