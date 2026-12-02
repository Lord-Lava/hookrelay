package com.hookrelay.bench;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.hookrelay.bench.BenchmarkReport.Floor;
import com.hookrelay.bench.BenchmarkSupport.Distribution;
import com.hookrelay.bench.BenchmarkSupport.Run;
import com.hookrelay.bench.BenchmarkSupport.RunResult;
import com.hookrelay.bench.BenchmarkSupport.Summary;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Pure unit tests for the capacity-benchmark harness (remediation step R5.4): nearest-rank
 * percentiles, the warm-up and median-of-three run plan, credential redaction in the environment
 * fingerprint and the result file layout. No infrastructure; these run in {@code check}.
 */
class BenchmarkSupportTest {

  /** The textbook nearest-rank example: 15, 20, 35, 40, 50 (shuffled below). */
  private static final List<Double> FIVE = List.of(40.0, 15.0, 50.0, 20.0, 35.0);

  // ==================== PERCENTILE TESTS ====================

  @ParameterizedTest(name = "p{0} of 15,20,35,40,50 = {1}")
  @CsvSource({"5, 15", "20, 15", "30, 20", "40, 20", "50, 35", "60, 35", "95, 50", "100, 50"})
  void givenSamples_whenPercentiles_thenNearestRankValues(double percentile, double expected) {
    // Given: FIVE

    // When
    double value = BenchmarkSupport.nearestRank(FIVE, percentile);

    // Then: an observed sample, never an interpolation
    assertThat(value).isEqualTo(expected);
    assertThat(FIVE).contains(value);
  }

  @ParameterizedTest(name = "p{0} of 1..20 = {1}")
  @CsvSource({"50, 10", "95, 19", "99, 20", "99.9, 20", "0.1, 1"})
  void givenTwentySamples_whenPercentiles_thenRankUsesExactDecimalArithmetic(
      double percentile, double expected) {
    // Given: 20, 19, ..., 1 (95 * 20 / 100 is exactly rank 19)
    List<Double> samples = new ArrayList<>();
    for (int value = 20; value >= 1; value--) {
      samples.add((double) value);
    }

    // When
    double value = BenchmarkSupport.nearestRank(samples, percentile);

    // Then
    assertThat(value).isEqualTo(expected);
  }

  @ParameterizedTest(name = "percentile {0}")
  @ValueSource(doubles = {0, -1, 100.5, Double.NaN})
  void givenPercentileOutOfRange_whenNearestRank_thenRejected(double percentile) {
    // Given: FIVE

    // When & Then
    assertThatThrownBy(() -> BenchmarkSupport.nearestRank(FIVE, percentile))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("Percentile");
  }

  @Test
  void givenNoSamples_whenDistribution_thenRejected() {
    // Given
    List<Double> none = List.of();

    // When & Then
    assertThatThrownBy(() -> BenchmarkSupport.distribution(none))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("sample");
  }

  @Test
  void givenSamples_whenDistribution_thenCountExtremesMeanAndPercentiles() {
    // Given: FIVE

    // When
    Distribution distribution = BenchmarkSupport.distribution(FIVE);

    // Then
    assertThat(distribution).isEqualTo(new Distribution(5, 15, 35, 50, 50, 50, 32));
  }

  @ParameterizedTest(name = "median of {0} = {1}")
  @CsvSource(
      delimiter = ';',
      value = {"3,1,2; 2", "4,1,3,2; 2.5", "7; 7"})
  void givenValues_whenMedian_thenMiddleOrMeanOfMiddles(String values, double expected) {
    // Given
    List<Double> parsed = Arrays.stream(values.split(",")).map(Double::valueOf).toList();

    // When
    double median = BenchmarkSupport.median(parsed);

    // Then
    assertThat(median).isEqualTo(expected);
  }

  // ==================== RUN PLAN TESTS ====================

  @Test
  void givenRunBody_whenMeasured_thenOneWarmupThenThreeMeasuredRunsInOrder() throws Exception {
    // Given
    List<String> calls = new ArrayList<>();

    // When
    List<Run> runs =
        BenchmarkSupport.measure((index, warmup) -> {
          calls.add(index + ":" + warmup);
          return new RunResult(index, List.of(), Map.of());
        });

    // Then
    assertThat(calls).containsExactly("0:true", "1:false", "2:false", "3:false");
    assertThat(runs).extracting(Run::warmup).containsExactly(true, false, false, false);
    assertThat(runs).extracting(Run::value).containsExactly(0.0, 1.0, 2.0, 3.0);
  }

  @Test
  void givenRuns_whenSummarised_thenWarmupDiscardedAndMedianReported() {
    // Given: a slow warm-up (cold JIT, cold caches) followed by three measured runs
    List<Run> runs =
        List.of(
            new Run(0, true, 100, List.of(900.0), Map.of()),
            new Run(1, false, 30, List.of(3.0, 4.0), Map.of()),
            new Run(2, false, 10, List.of(1.0), Map.of()),
            new Run(3, false, 20, List.of(2.0), Map.of()));

    // When
    Summary summary = BenchmarkSupport.summarise(runs);
    List<Double> pooled = BenchmarkSupport.pooledSamples(runs);

    // Then: the warm-up affects neither the median nor the pooled samples
    assertThat(summary).isEqualTo(new Summary(1, 3, 20, 10, 30, 100));
    assertThat(pooled).containsExactly(3.0, 4.0, 1.0, 2.0);
  }

  @Test
  void givenOnlyWarmupRuns_whenSummarised_thenRejected() {
    // Given
    List<Run> runs = List.of(new Run(0, true, 1, List.of(), Map.of()));

    // When & Then
    assertThatThrownBy(() -> BenchmarkSupport.summarise(runs))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("measured");
  }

  // ==================== FLOOR TESTS ====================

  @ParameterizedTest(name = "observed {0} against <= 60: met={1}")
  @CsvSource({"59.9, true", "60, true", "60.1, false"})
  void givenObservedValue_whenAtMostFloor_thenMetOnlyWithinLimit(double observed, boolean met) {
    // Given / When
    Floor floor = Floor.atMost("10,000 rows in <= 60 s", 60, observed);

    // Then
    assertThat(floor.met()).isEqualTo(met);
    assertThat(floor.comparison()).isEqualTo("<=");
  }

  @ParameterizedTest(name = "observed {0} against >= 50: met={1}")
  @CsvSource({"49.9, false", "50, true", "75, true"})
  void givenObservedValue_whenAtLeastFloor_thenMetOnlyAboveLimit(double observed, boolean met) {
    // Given / When
    Floor floor = Floor.atLeast(">= 50 deliveries/s", 50, observed);

    // Then
    assertThat(floor.met()).isEqualTo(met);
  }

  // ==================== ENVIRONMENT TESTS ====================

  @Test
  void givenCredentialLikeJvmArguments_whenRedacted_thenValuesHiddenAndHomeShortened() {
    // Given
    List<String> arguments =
        List.of(
            "-Djavax.net.ssl.trustStorePassword=changeit",
            "-Dservice.api-key=abc",
            "-Dhookrelay.bench.report-dir=/home/runner/work/build/reports/bench",
            "-Xmx3g");

    // When
    List<String> redacted = BenchmarkSupport.redactJvmArguments(arguments, "/home/runner");

    // Then
    assertThat(redacted)
        .containsExactly(
            "-Djavax.net.ssl.trustStorePassword=<redacted>",
            "-Dservice.api-key=<redacted>",
            "-Dhookrelay.bench.report-dir=~/work/build/reports/bench",
            "-Xmx3g");
  }

  // ==================== REPORT TESTS ====================

  @Test
  void givenMeasuredRuns_whenReportWritten_thenJsonHasMedianPercentilesFloorAndEnvironment(
      @TempDir Path directory) throws Exception {
    // Given
    List<Run> runs =
        List.of(
            new Run(0, true, 9, List.of(9.0), Map.of("rows", 10)),
            new Run(1, false, 3, List.of(1.0, 2.0), Map.of("rows", 10)),
            new Run(2, false, 2, List.of(3.0), Map.of("rows", 10)),
            new Run(3, false, 1, List.of(4.0), Map.of("rows", 10)));
    BenchmarkReport report =
        BenchmarkReport.named("unit-report", "report layout")
            .metric("drainSeconds", "s")
            .datasetSize(10)
            .configuration("batchSize", 25)
            .runs(runs, "batchMs")
            .floor(Floor.atMost("<= 60 s", 60, 2))
            .target(">= 500 msg/s");

    // When
    Path file = report.write(directory, Map.of("cpu", Map.of("model", "test")));

    // Then
    assertThat(file).isEqualTo(directory.resolve("unit-report.json"));
    JsonNode json = JsonMapper.builder().build().readTree(Files.readString(file));
    assertThat(json.path("schemaVersion").asInt()).isEqualTo(BenchmarkReport.SCHEMA_VERSION);
    assertThat(json.path("median").asDouble()).isEqualTo(2.0);
    assertThat(json.path("p50").asDouble()).isEqualTo(2.0);
    assertThat(json.path("p99").asDouble()).isEqualTo(4.0);
    assertThat(json.path("samples").path("count").asInt()).isEqualTo(4);
    assertThat(json.path("runs")).hasSize(4);
    assertThat(json.path("runs").get(0).path("warmup").asBoolean()).isTrue();
    // Then: every run keeps its raw samples; the measured ones reproduce the pooled percentiles
    assertThat(json.path("runs").get(0).path("rawSamples").valueStream().map(JsonNode::asDouble))
        .containsExactly(9.0);
    List<Double> pooled = new ArrayList<>();
    for (int index = 1; index < 4; index++) {
      json.path("runs")
          .get(index)
          .path("rawSamples")
          .valueStream()
          .map(JsonNode::asDouble)
          .forEach(pooled::add);
    }
    assertThat(pooled).containsExactly(1.0, 2.0, 3.0, 4.0);
    assertThat(BenchmarkSupport.nearestRank(pooled, 99)).isEqualTo(json.path("p99").asDouble());
    assertThat(json.path("floor").path("met").asBoolean()).isTrue();
    assertThat(json.path("targets").get(0).path("status").asString()).isEqualTo("APPROVED");
    assertThat(json.path("targets").get(0).path("approvedBy").asString()).contains("2026-12-02");
    assertThat(json.path("targets").get(0).path("referenceEnvironment").asString())
        .contains("ubuntu-24.04");
    assertThat(json.path("environment").path("cpu").path("model").asString()).isEqualTo("test");
  }

  @ParameterizedTest(name = "name {0}")
  @ValueSource(strings = {"Upper", "has space", "-leading", ""})
  void givenInvalidName_whenReportNamed_thenRejected(String name) {
    // When & Then
    assertThatThrownBy(() -> BenchmarkReport.named(name, "x"))
        .isInstanceOf(IllegalArgumentException.class);
  }
}
