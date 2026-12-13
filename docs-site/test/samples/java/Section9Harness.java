// Runs the Java example of docs/receiving-webhooks.md section 9 (extracted by scripts/run-samples.ts)
// on the verification cases, with each case's clock passed as the example's `now` parameter.
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.Base64;

public final class Section9Harness {
  public static void main(String[] args) throws Exception {
    int failures = 0;
    for (String line : Files.readString(Path.of(args[0]), StandardCharsets.UTF_8).strip().split("\n")) {
      String[] f = line.split("\t", -1);
      boolean expected = Boolean.parseBoolean(f[7]);
      boolean actual = WebhookVerifier.verify(f[1], f[2], f[3], Base64.getDecoder().decode(f[4]), f[5],
          Instant.ofEpochSecond(Long.parseLong(f[6])));
      if (actual == expected) {
        System.out.println("PASS " + f[0]);
      } else {
        failures++;
        System.out.println("FAIL " + f[0] + " (expected " + expected + ", got " + actual + ")");
      }
    }
    System.exit(failures == 0 ? 0 : 1);
  }
}
