// Runs the verification cases (cases.tsv) against samples/java/WebhookVerifier.java with a fixed
// clock per case.
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Base64;

public final class Harness {
  public static void main(String[] args) throws Exception {
    int failures = 0;
    for (String line : Files.readString(Path.of(args[0]), StandardCharsets.UTF_8).strip().split("\n")) {
      String[] f = line.split("\t", -1);
      Clock clock = Clock.fixed(Instant.ofEpochSecond(Long.parseLong(f[6])), ZoneOffset.UTC);
      boolean expected = Boolean.parseBoolean(f[7]);
      boolean actual = WebhookVerifier.verify(f[1], f[2], f[3], Base64.getDecoder().decode(f[4]), f[5], clock);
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
