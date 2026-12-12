// Runs the Java example of docs/receiving-webhooks.md section 9 (extracted by scripts/run-samples.ts).
// The example reads Instant.now() itself and has no clock parameter, so the known-answer vectors,
// whose timestamp lies in the past, can only prove its rejection path here: every case must be
// rejected as stale. Running the accepting cases needs the `now` parameter that DD.2 adds to the
// examples (docs/DEVELOPER_DOCS_PLAN.md, DD.1 note of 2026-12-11).
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Base64;

public final class Section9Harness {
  public static void main(String[] args) throws Exception {
    int failures = 0;
    for (String line : Files.readString(Path.of(args[0]), StandardCharsets.UTF_8).strip().split("\n")) {
      String[] f = line.split("\t", -1);
      boolean actual = WebhookVerifier.verify(f[1], f[2], f[3], Base64.getDecoder().decode(f[4]), f[5]);
      String name = f[0] + "_withSystemClock_thenRejectedAsStale";
      if (!actual) {
        System.out.println("PASS " + name);
      } else {
        failures++;
        System.out.println("FAIL " + name + " (accepted a timestamp outside the tolerance)");
      }
    }
    System.exit(failures == 0 ? 0 : 1);
  }
}
