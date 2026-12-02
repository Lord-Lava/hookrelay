package com.hookrelay.bench;

import com.hookrelay.testsupport.containers.SharedContainers;
import java.io.IOException;
import java.lang.management.GarbageCollectorMXBean;
import java.lang.management.ManagementFactory;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;
import tools.jackson.databind.SerializationFeature;
import tools.jackson.databind.json.JsonMapper;

/**
 * The shared harness of the capacity benchmarks (remediation step R5.4, {@code
 * docs/capacity/README.md}).
 *
 * <ul>
 *   <li><b>Run plan.</b> {@link #measure} runs a benchmark body {@value #WARMUP_RUNS} time as a
 *       warm-up, whose result is discarded, and then {@value #MEASURED_RUNS} measured times; {@link
 *       #summarise} reports the median of the measured runs.
 *   <li><b>Percentiles.</b> {@link #nearestRank} is the nearest-rank percentile: the smallest
 *       sample such that at least {@code p} percent of the samples are at most that value. No
 *       interpolation, so every reported percentile is an observed sample.
 *   <li><b>Environment fingerprint.</b> {@link #environment()} records the hardware, operating
 *       system, JDK, JVM flags, Docker engine, container images and commit a result was measured
 *       on. A number without its fingerprint is not evidence.
 *   <li><b>JSON.</b> {@link #writeJson} writes a result file into the directory named by the system
 *       property {@value #REPORT_DIRECTORY_PROPERTY} (set by the Gradle {@code bench} task).
 * </ul>
 *
 * <p>Nothing here asserts a timing; each benchmark compares its own median with its floor after
 * writing the result, so a failed floor still leaves its evidence behind.
 */
public final class BenchmarkSupport {

  /** Runs whose result is discarded before the measured runs. */
  public static final int WARMUP_RUNS = 1;

  /** Measured runs; their median is the reported value. */
  public static final int MEASURED_RUNS = 3;

  /**
   * Status of every target: the maintainer approved the targets proposed by remediation step R5.4
   * on 2026-12-02 (ruling X-16), measured on the reference environment.
   */
  public static final String APPROVED = "APPROVED";

  /** Who approved the targets, and when. */
  public static final String APPROVED_BY = "HookRelay maintainer, 2026-12-02 (ruling X-16)";

  /**
   * The environment every target refers to: the GitHub-hosted ubuntu-24.04 runner of the nightly
   * bench job. Results from any other machine are labelled non-reference.
   */
  public static final String REFERENCE_ENVIRONMENT =
      "GitHub-hosted ubuntu-24.04 runner, nightly bench job (.github/workflows/nightly.yml)";

  /** System property naming the result directory. */
  public static final String REPORT_DIRECTORY_PROPERTY = "hookrelay.bench.report-dir";

  private static final Path DEFAULT_REPORT_DIRECTORY = Path.of("build", "reports", "bench");
  private static final Duration COMMAND_TIMEOUT = Duration.ofSeconds(20);
  private static final Pattern SENSITIVE_NAME =
      Pattern.compile("(?i).*(pass|secret|token|credential|key).*");
  private static final JsonMapper JSON =
      JsonMapper.builder().enable(SerializationFeature.INDENT_OUTPUT).build();

  private static Map<String, Object> environment;

  private BenchmarkSupport() {}

  // ==================== STATISTICS ====================

  /**
   * The nearest-rank percentile of {@code samples}: the sample at rank {@code ceil(p / 100 * n)} of
   * the ascending order (rank 1 for the smallest p).
   *
   * @param percentile greater than 0 and at most 100
   * @throws IllegalArgumentException when there is no sample or the percentile is out of range
   */
  public static double nearestRank(Collection<Double> samples, double percentile) {
    return nearestRankOfSorted(sorted(samples), percentile);
  }

  /** Median of {@code values}: the middle value, or the mean of the two middle values. */
  public static double median(Collection<Double> values) {
    double[] sorted = sorted(values);
    int middle = sorted.length / 2;
    return sorted.length % 2 == 1 ? sorted[middle] : (sorted[middle - 1] + sorted[middle]) / 2;
  }

  /** Count, extremes, mean and the nearest-rank p50, p95 and p99 of {@code samples}. */
  public static Distribution distribution(Collection<Double> samples) {
    double[] sorted = sorted(samples);
    double sum = 0;
    for (double sample : sorted) {
      sum += sample;
    }
    return new Distribution(
        sorted.length,
        round(sorted[0]),
        round(nearestRankOfSorted(sorted, 50)),
        round(nearestRankOfSorted(sorted, 95)),
        round(nearestRankOfSorted(sorted, 99)),
        round(sorted[sorted.length - 1]),
        round(sum / sorted.length));
  }

  /** {@code value} rounded half-up to three decimal places, for readable result files. */
  public static double round(double value) {
    return BigDecimal.valueOf(value).setScale(3, RoundingMode.HALF_UP).doubleValue();
  }

  // ==================== RUN PLAN ====================

  /**
   * Runs {@code body} {@value #WARMUP_RUNS} time as a warm-up and then {@value #MEASURED_RUNS}
   * times, in that order, each on the caller's thread.
   *
   * @return every run in execution order, the warm-up first
   */
  public static List<Run> measure(RunBody body) throws Exception {
    List<Run> runs = new ArrayList<>(WARMUP_RUNS + MEASURED_RUNS);
    for (int index = 0; index < WARMUP_RUNS + MEASURED_RUNS; index++) {
      boolean warmup = index < WARMUP_RUNS;
      RunResult result = body.run(index, warmup);
      runs.add(new Run(index, warmup, result.value(), result.samples(), result.details()));
    }
    return List.copyOf(runs);
  }

  /**
   * Discards the warm-up runs and summarises the measured ones.
   *
   * @throws IllegalArgumentException when no run was measured
   */
  public static Summary summarise(List<Run> runs) {
    List<Double> measured = runs.stream().filter(run -> !run.warmup()).map(Run::value).toList();
    if (measured.isEmpty()) {
      throw new IllegalArgumentException("No measured run to summarise");
    }
    double median = median(measured);
    double min = measured.stream().mapToDouble(Double::doubleValue).min().orElseThrow();
    double max = measured.stream().mapToDouble(Double::doubleValue).max().orElseThrow();
    return new Summary(
        runs.size() - measured.size(),
        measured.size(),
        round(median),
        round(min),
        round(max),
        median == 0 ? 0 : round((max - min) / median * 100));
  }

  /**
   * The per-item samples (latencies) of every measured run, pooled; the warm-up's are discarded.
   */
  public static List<Double> pooledSamples(List<Run> runs) {
    return runs.stream()
        .filter(run -> !run.warmup())
        .flatMap(run -> run.samples().stream())
        .toList();
  }

  // ==================== ENVIRONMENT FINGERPRINT ====================

  /**
   * The environment this JVM measures in, captured once: commit, CPU model and cores, physical
   * memory, operating system, JDK, JVM flags, the Docker engine (its CPU and memory limits are what
   * the containers get) and the container images. Values that cannot be determined are recorded as
   * {@code "unavailable"}, never guessed. Paths under the user's home directory are shortened to
   * {@code ~} and JVM flags that look like credentials are redacted.
   */
  public static synchronized Map<String, Object> environment() {
    if (environment == null) {
      environment = Collections.unmodifiableMap(captureEnvironment());
    }
    return environment;
  }

  /**
   * JVM input arguments with the values of credential-like system properties replaced and home
   * directory paths shortened.
   */
  static List<String> redactJvmArguments(List<String> arguments, String userHome) {
    List<String> redacted = new ArrayList<>(arguments.size());
    for (String argument : arguments) {
      int equals = argument.indexOf('=');
      if (equals > 0 && SENSITIVE_NAME.matcher(argument.substring(0, equals)).matches()) {
        redacted.add(argument.substring(0, equals + 1) + "<redacted>");
      } else {
        redacted.add(shortenHome(argument, userHome));
      }
    }
    return List.copyOf(redacted);
  }

  private static Map<String, Object> captureEnvironment() {
    String userHome = System.getProperty("user.home", "");
    Map<String, Object> captured = new LinkedHashMap<>();
    captured.put("capturedAt", Instant.now().toString());
    captured.put("commit", commit());
    Map<String, Object> cpu = new LinkedHashMap<>();
    cpu.put("model", cpuModel());
    cpu.put("logicalCores", Runtime.getRuntime().availableProcessors());
    cpu.put("architecture", System.getProperty("os.arch"));
    captured.put("cpu", cpu);
    captured.put("memoryBytes", physicalMemoryBytes());
    captured.put(
        "os",
        orderedMap(
            "name", System.getProperty("os.name"), "version", System.getProperty("os.version")));
    Map<String, Object> jdk = new LinkedHashMap<>();
    jdk.put("version", System.getProperty("java.version"));
    jdk.put("runtimeVersion", System.getProperty("java.runtime.version"));
    jdk.put("vendor", System.getProperty("java.vendor"));
    jdk.put("vm", System.getProperty("java.vm.name"));
    captured.put("jdk", jdk);
    Map<String, Object> jvm = new LinkedHashMap<>();
    jvm.put(
        "inputArguments",
        redactJvmArguments(ManagementFactory.getRuntimeMXBean().getInputArguments(), userHome));
    jvm.put("maxHeapBytes", Runtime.getRuntime().maxMemory());
    jvm.put(
        "garbageCollectors",
        ManagementFactory.getGarbageCollectorMXBeans().stream()
            .map(GarbageCollectorMXBean::getName)
            .toList());
    captured.put("jvm", jvm);
    captured.put("docker", docker());
    captured.put(
        "containerImages",
        List.of(image(SharedContainers.POSTGRES_IMAGE), image(SharedContainers.RABBITMQ_IMAGE)));
    captured.put("ci", ci());
    return captured;
  }

  private static Map<String, Object> commit() {
    Map<String, Object> commit = new LinkedHashMap<>();
    Optional<String> sha =
        command("git", "rev-parse", "HEAD")
            .filter(value -> !value.isBlank())
            .or(() -> Optional.ofNullable(System.getenv("GITHUB_SHA")));
    commit.put("sha", sha.orElse("unavailable"));
    commit.put(
        "sha7", sha.map(value -> value.substring(0, Math.min(7, value.length()))).orElse(""));
    commit.put(
        "trackedChanges",
        command("git", "status", "--porcelain", "--untracked-files=no")
            .map(status -> status.isBlank() ? "none" : "uncommitted changes present")
            .orElse("unavailable"));
    return commit;
  }

  private static String cpuModel() {
    if (isMac()) {
      return command("sysctl", "-n", "machdep.cpu.brand_string")
          .filter(value -> !value.isBlank())
          .orElse("unavailable");
    }
    return procField(Path.of("/proc/cpuinfo"), "model name").orElse("unavailable");
  }

  private static Object physicalMemoryBytes() {
    if (isMac()) {
      return command("sysctl", "-n", "hw.memsize")
          .filter(value -> value.matches("[0-9]+"))
          .map(Long::parseLong)
          .map(Object.class::cast)
          .orElse("unavailable");
    }
    return procField(Path.of("/proc/meminfo"), "MemTotal")
        .map(value -> value.replaceAll("[^0-9]", ""))
        .filter(digits -> !digits.isEmpty())
        .map(digits -> Long.parseLong(digits) * 1024)
        .map(Object.class::cast)
        .orElse("unavailable");
  }

  private static Map<String, Object> docker() {
    String format =
        "{{.ServerVersion}}|{{.NCPU}}|{{.MemTotal}}|{{.OperatingSystem}}|{{.Architecture}}"
            + "|{{.KernelVersion}}";
    Optional<String[]> info =
        command("docker", "info", "--format", format)
            .map(value -> value.split("\\|", -1))
            .filter(fields -> fields.length == 6);
    if (info.isEmpty()) {
      return orderedMap("serverVersion", "unavailable");
    }
    String[] fields = info.get();
    Map<String, Object> docker = new LinkedHashMap<>();
    docker.put("serverVersion", fields[0]);
    docker.put("cpus", fields[1]);
    docker.put("memoryBytes", fields[2]);
    docker.put("operatingSystem", fields[3]);
    docker.put("architecture", fields[4]);
    docker.put("kernelVersion", fields[5]);
    return docker;
  }

  private static Map<String, Object> image(String reference) {
    return orderedMap(
        "image",
        reference,
        "id",
        command("docker", "image", "inspect", "--format", "{{.Id}}", reference)
            .filter(value -> value.startsWith("sha256:"))
            .orElse("unavailable"));
  }

  private static Map<String, Object> ci() {
    return orderedMap(
        "githubActions",
        System.getenv("GITHUB_ACTIONS") != null,
        "runnerOs",
        Optional.ofNullable(System.getenv("RUNNER_OS")).orElse("none"));
  }

  private static Optional<String> procField(Path file, String name) {
    try {
      return Files.readAllLines(file, StandardCharsets.UTF_8).stream()
          .filter(line -> line.startsWith(name))
          .map(line -> line.substring(line.indexOf(':') + 1).trim())
          .findFirst();
    } catch (IOException unreadable) {
      return Optional.empty();
    }
  }

  /**
   * Runs a local command with a bound on its duration; its output goes to a temporary file so a
   * hung command cannot block the reader. Empty when the command is missing, fails or times out;
   * the trimmed output (possibly blank) otherwise.
   */
  private static Optional<String> command(String... command) {
    Path output = null;
    try {
      output = Files.createTempFile("hookrelay-bench-", ".out");
      Process process =
          new ProcessBuilder(command)
              .redirectErrorStream(true)
              .redirectOutput(output.toFile())
              .start();
      process.getOutputStream().close();
      if (!process.waitFor(COMMAND_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS)) {
        process.destroyForcibly();
        return Optional.empty();
      }
      String text = Files.readString(output, StandardCharsets.UTF_8).trim();
      return process.exitValue() == 0 ? Optional.of(text) : Optional.empty();
    } catch (IOException unavailable) {
      return Optional.empty();
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
      return Optional.empty();
    } finally {
      if (output != null) {
        try {
          Files.deleteIfExists(output);
        } catch (IOException ignored) {
          // A leftover temporary file is harmless.
        }
      }
    }
  }

  private static boolean isMac() {
    return System.getProperty("os.name", "").toLowerCase().contains("mac");
  }

  private static String shortenHome(String text, String userHome) {
    return userHome.isEmpty() ? text : text.replace(userHome, "~");
  }

  private static Map<String, Object> orderedMap(Object... keysAndValues) {
    Map<String, Object> map = new LinkedHashMap<>();
    for (int index = 0; index < keysAndValues.length; index += 2) {
      map.put((String) keysAndValues[index], keysAndValues[index + 1]);
    }
    return map;
  }

  // ==================== JSON ====================

  /** The result directory: {@value #REPORT_DIRECTORY_PROPERTY}, or {@code build/reports/bench}. */
  public static Path reportDirectory() {
    String configured = System.getProperty(REPORT_DIRECTORY_PROPERTY);
    return configured == null || configured.isBlank()
        ? DEFAULT_REPORT_DIRECTORY
        : Path.of(configured);
  }

  /** Writes {@code value} as indented JSON to {@code file}, creating its directory. */
  public static Path writeJson(Path file, Object value) throws IOException {
    Path directory = file.toAbsolutePath().getParent();
    if (directory != null) {
      Files.createDirectories(directory);
    }
    Files.writeString(file, JSON.writeValueAsString(value) + System.lineSeparator());
    return file;
  }

  // ==================== HELPERS ====================

  private static double[] sorted(Collection<Double> samples) {
    if (samples.isEmpty()) {
      throw new IllegalArgumentException("At least one sample is required");
    }
    return samples.stream().mapToDouble(Double::doubleValue).sorted().toArray();
  }

  private static double nearestRankOfSorted(double[] sorted, double percentile) {
    if (!(percentile > 0 && percentile <= 100)) {
      throw new IllegalArgumentException("Percentile must be greater than 0 and at most 100");
    }
    // Exact decimal arithmetic: 95 * 20 / 100 must be rank 19, not 20 after a rounding error.
    int rank =
        BigDecimal.valueOf(percentile)
            .multiply(BigDecimal.valueOf(sorted.length))
            .divide(BigDecimal.valueOf(100), 0, RoundingMode.CEILING)
            .intValueExact();
    return sorted[Math.max(1, rank) - 1];
  }

  // ==================== TYPES ====================

  /** One run of a benchmark body. */
  @FunctionalInterface
  public interface RunBody {

    /**
     * Performs one run.
     *
     * @param index position in the plan, 0 for the warm-up
     * @param warmup whether the result is discarded
     */
    RunResult run(int index, boolean warmup) throws Exception;
  }

  /**
   * What one run measured.
   *
   * @param value the run's primary metric (for example the drain time in seconds)
   * @param samples per-item samples of the run (for example latencies in milliseconds), may be
   *     empty
   * @param details further measurements of the run, written to the result as they are
   */
  public record RunResult(double value, List<Double> samples, Map<String, Object> details) {

    public RunResult {
      samples = List.copyOf(samples);
      details = Collections.unmodifiableMap(new LinkedHashMap<>(details));
    }
  }

  /** One executed run; {@code warmup} runs are excluded from every summary. */
  public record Run(
      int index, boolean warmup, double value, List<Double> samples, Map<String, Object> details) {}

  /**
   * The measured runs of a benchmark.
   *
   * @param warmupRuns runs discarded
   * @param measuredRuns runs summarised
   * @param median the reported value
   * @param min smallest measured value
   * @param max largest measured value
   * @param spreadPercent {@code (max - min) / median}, in percent
   */
  public record Summary(
      int warmupRuns,
      int measuredRuns,
      double median,
      double min,
      double max,
      double spreadPercent) {}

  /** Count, extremes, mean and nearest-rank percentiles of a set of samples. */
  public record Distribution(
      int count, double min, double p50, double p95, double p99, double max, double mean) {}
}
