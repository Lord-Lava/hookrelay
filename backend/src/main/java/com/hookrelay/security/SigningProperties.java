package com.hookrelay.security;

import java.util.Map;
import java.util.stream.Collectors;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Signing-secret encryption keys ({@code hookrelay.signing.*}).
 *
 * <p>{@code encryption-key} and {@code key-version} are the current master key and its label.
 * {@code decryption-keys} maps retired key versions to their base64 keys so older ciphertexts stay
 * readable. Entries with a blank value are dropped, so an unset placeholder such as {@code v1:
 * ${SIGNING_DECRYPTION_KEY_V1:}} cannot fail startup. Supply the map as YAML under {@code
 * hookrelay.signing.decryption-keys} or through {@code SPRING_APPLICATION_JSON} (ADR-010).
 */
@ConfigurationProperties("hookrelay.signing")
public record SigningProperties(
    String encryptionKey, String keyVersion, Map<String, String> decryptionKeys) {
  public SigningProperties {
    keyVersion = keyVersion == null ? "v1" : keyVersion;
    decryptionKeys =
        decryptionKeys == null
            ? Map.of()
            : decryptionKeys.entrySet().stream()
                .filter(entry -> entry.getValue() != null && !entry.getValue().isBlank())
                .collect(Collectors.toUnmodifiableMap(Map.Entry::getKey, Map.Entry::getValue));
  }

  @Override
  public String toString() {
    return "SigningProperties[redacted]";
  }
}
