// Verify a webhook signature with the JDK only (no dependencies).
// Pass the raw request body bytes, never re-serialized JSON.
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.time.Clock;
import java.util.Base64;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

public final class WebhookVerifier {
  private static final long TOLERANCE_SECONDS = 300;

  private WebhookVerifier() {}

  /** The 32-byte HMAC key of a whsec_ secret, in the standard or the legacy URL-safe alphabet. */
  public static byte[] decodeSecret(String secret) {
    String encoded = secret.substring("whsec_".length());
    if (encoded.indexOf('-') >= 0 || encoded.indexOf('_') >= 0) {
      return Base64.getUrlDecoder().decode(encoded);
    }
    return Base64.getDecoder().decode(encoded);
  }

  /** Returns true only for a valid signature with a fresh timestamp; pass Clock.systemUTC() in production. */
  public static boolean verify(String secret, String id, String timestamp, byte[] rawBody,
      String signatureHeader, Clock clock) throws GeneralSecurityException {
    if (!timestamp.matches("[0-9]{1,18}")
        || Math.abs(clock.instant().getEpochSecond() - Long.parseLong(timestamp)) > TOLERANCE_SECONDS) {
      return false;
    }
    Mac mac = Mac.getInstance("HmacSHA256");
    mac.init(new SecretKeySpec(decodeSecret(secret), "HmacSHA256"));
    mac.update((id + "." + timestamp + ".").getBytes(StandardCharsets.UTF_8));
    byte[] expected = Base64.getEncoder().encode(mac.doFinal(rawBody));
    for (String item : signatureHeader.split(" ")) {
      if (item.startsWith("v1,")
          && MessageDigest.isEqual(expected, item.substring(3).getBytes(StandardCharsets.US_ASCII))) {
        return true;
      }
    }
    return false;
  }
}
