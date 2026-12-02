package com.hookrelay.bench;

import com.hookrelay.bench.BenchmarkSupport.Distribution;
import com.hookrelay.bench.BenchmarkSupport.Run;
import com.hookrelay.bench.BenchmarkSupport.Summary;
import java.io.IOException;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * One benchmark result file ({@code build/reports/bench/<name>.json}, remediation step R5.4).
 *
 * <p>Fields, in order: {@code schemaVersion}, {@code benchmark}, {@code description}, {@code
 * metric} and {@code unit} of the primary value, {@code datasetSize}, {@code configuration}, the
 * measured {@code median} with its {@code summary}, the nearest-rank {@code p50}/{@code p95}/{@code
 * p99} of the pooled per-item samples ({@code samplesMetric} names them), every {@code run}
 * (warm-up included and flagged) with its distribution and its unrounded {@code rawSamples} (so the
 * pooled percentiles can be recomputed and the measurements re-analysed), values derived from the
 * median, the {@code floor} that gates the benchmark, the {@code targets} (approved, each with its
 * reference environment), {@code findings}, the time span and the {@link
 * BenchmarkSupport#environment() environment fingerprint}.
 */
public final class BenchmarkReport {

  /** Version of this file layout; bump it when a field changes meaning. */
  public static final int SCHEMA_VERSION = 1;

  private final String name;
  private final Map<String, Object> fields = new LinkedHashMap<>();
  private final Map<String, Object> configuration = new LinkedHashMap<>();
  private final List<Map<String, Object>> targets = new ArrayList<>();
  private final List<String> findings = new ArrayList<>();
  private final Instant startedAt = Instant.now();
  private final Map<String, Object> derived = new LinkedHashMap<>();
  private Map<String, Object> results = Map.of();
  private Floor floor;

  private BenchmarkReport(String name, String description) {
    this.name = name;
    fields.put("schemaVersion", SCHEMA_VERSION);
    fields.put("benchmark", name);
    fields.put("description", description);
  }

  /** Starts a result; {@code name} is also the file name. */
  public static BenchmarkReport named(String name, String description) {
    if (!name.matches("[a-z0-9][a-z0-9-]{0,63}")) {
      throw new IllegalArgumentException("Benchmark name must be lowercase kebab case: " + name);
    }
    return new BenchmarkReport(name, description);
  }

  /** The primary metric each run reports, for example {@code drainSeconds} in {@code s}. */
  public BenchmarkReport metric(String metric, String unit) {
    fields.put("metric", metric);
    fields.put("unit", unit);
    return this;
  }

  /** Rows, deliveries or requests per measured run. */
  public BenchmarkReport datasetSize(long size) {
    fields.put("datasetSize", size);
    return this;
  }

  /** A setting the result depends on (batch size, poll interval, worker count). */
  public BenchmarkReport configuration(String key, Object value) {
    configuration.put(key, value);
    return this;
  }

  /**
   * The runs: summary and median of the measured runs, and the distribution of their pooled
   * samples, named {@code samplesMetric} (for example {@code batchMs}).
   */
  public BenchmarkReport runs(List<Run> runs, String samplesMetric) {
    Summary summary = BenchmarkSupport.summarise(runs);
    Map<String, Object> runResults = new LinkedHashMap<>();
    runResults.put("median", summary.median());
    runResults.put("summary", summary);
    List<Double> pooled = BenchmarkSupport.pooledSamples(runs);
    if (!pooled.isEmpty()) {
      Distribution distribution = BenchmarkSupport.distribution(pooled);
      runResults.put("samplesMetric", samplesMetric);
      runResults.put("p50", distribution.p50());
      runResults.put("p95", distribution.p95());
      runResults.put("p99", distribution.p99());
      runResults.put("samples", distribution);
    }
    List<Map<String, Object>> runList = new ArrayList<>(runs.size());
    for (Run run : runs) {
      Map<String, Object> entry = new LinkedHashMap<>();
      entry.put("index", run.index());
      entry.put("warmup", run.warmup());
      entry.put("value", BenchmarkSupport.round(run.value()));
      if (!run.samples().isEmpty()) {
        entry.put("samples", BenchmarkSupport.distribution(run.samples()));
        // The evidence behind the distributions; this full file is the nightly 90-day artifact,
        // the committed compact summary (scripts/bench/collect_results.py) leaves them out.
        entry.put("rawSamples", run.samples());
      }
      entry.putAll(run.details());
      runList.add(entry);
    }
    runResults.put("runs", runList);
    results = runResults;
    return this;
  }

  /** A value derived from the median, for example {@code medianMessagesPerSecond}. */
  public BenchmarkReport derived(String key, Object value) {
    derived.put(key, value);
    return this;
  }

  /** The lenient floor this benchmark gates on. */
  public BenchmarkReport floor(Floor gate) {
    floor = gate;
    return this;
  }

  /**
   * An approved target ({@value BenchmarkSupport#APPROVED}, {@value BenchmarkSupport#APPROVED_BY});
   * it applies to {@value BenchmarkSupport#REFERENCE_ENVIRONMENT}.
   */
  public BenchmarkReport target(String description) {
    Map<String, Object> target = new LinkedHashMap<>();
    target.put("target", description);
    target.put("status", BenchmarkSupport.APPROVED);
    target.put("approvedBy", BenchmarkSupport.APPROVED_BY);
    target.put("referenceEnvironment", BenchmarkSupport.REFERENCE_ENVIRONMENT);
    targets.add(target);
    return this;
  }

  /** An observation the numbers support, for the capacity document. */
  public BenchmarkReport finding(String text) {
    findings.add(text);
    return this;
  }

  /** Writes {@code <report directory>/<name>.json} with the environment fingerprint. */
  public Path write() throws IOException {
    return write(BenchmarkSupport.reportDirectory(), BenchmarkSupport.environment());
  }

  /** Writes {@code <directory>/<name>.json} with the given environment. */
  Path write(Path directory, Map<String, Object> environment) throws IOException {
    return BenchmarkSupport.writeJson(directory.resolve(name + ".json"), toMap(environment));
  }

  /** The result as it is written. */
  Map<String, Object> toMap(Map<String, Object> environment) {
    Map<String, Object> report = new LinkedHashMap<>(fields);
    report.put("configuration", configuration);
    report.putAll(results);
    report.putAll(derived);
    if (floor != null) {
      report.put("floor", floor);
    }
    report.put("targets", targets);
    report.put("findings", findings);
    report.put("startedAt", startedAt.toString());
    report.put("finishedAt", Instant.now().toString());
    report.put("environment", environment);
    return report;
  }

  /**
   * A lenient automated gate: the observed value compared with a limit.
   *
   * @param description the floor in words, for example {@code 10,000 rows drained in <= 60 s}
   * @param comparison {@code <=} or {@code >=}
   * @param limit the bound
   * @param observed the value compared (normally the median)
   * @param met whether {@code observed comparison limit} holds
   */
  public record Floor(
      String description, String comparison, double limit, double observed, boolean met) {

    /** Met when {@code observed <= limit}. */
    public static Floor atMost(String description, double limit, double observed) {
      return new Floor(
          description, "<=", limit, BenchmarkSupport.round(observed), observed <= limit);
    }

    /** Met when {@code observed >= limit}. */
    public static Floor atLeast(String description, double limit, double observed) {
      return new Floor(
          description, ">=", limit, BenchmarkSupport.round(observed), observed >= limit);
    }
  }
}
