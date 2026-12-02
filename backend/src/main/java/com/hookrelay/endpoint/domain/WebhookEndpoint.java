package com.hookrelay.endpoint.domain;

import java.time.Instant;
import java.util.UUID;
import lombok.Builder;

/**
 * An endpoint row. {@code signingSecretFormat} is the stored ciphertext format of the signing
 * secret (1 = no additional authenticated data, 2 = bound to project and endpoint id; ADR-010).
 */
@Builder
public record WebhookEndpoint(
    UUID id,
    UUID projectId,
    String url,
    String description,
    String signingSecretCiphertext,
    byte[] nonce,
    String keyVersion,
    int signingSecretFormat,
    boolean enabled,
    Instant createdAt,
    Instant updatedAt,
    Instant deletedAt) {}
