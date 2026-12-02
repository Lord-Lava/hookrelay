package com.hookrelay.docs;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * Keeps {@code docs/receiving-webhooks.md} aligned with the signer's known-answer vectors in {@code
 * HmacSha256WebhookSignerTest}. The Gradle test task declares the document as an input, so these
 * tests re-run whenever it changes.
 */
class ReceivingWebhooksDocumentationTest {

  private static final Path DOCUMENT = Path.of("../docs/receiving-webhooks.md");

  private String document;

  @BeforeEach
  void readDocument() throws IOException {
    document = Files.readString(DOCUMENT, StandardCharsets.UTF_8);
  }

  // ==================== KNOWN-ANSWER VECTOR TESTS ====================

  @Test
  void
      givenReceiverDocumentation_whenRead_thenContainsBothKnownAnswerVectorsAndTheOpensslCommand() {
    // Given
    String content = document;

    // When / Then
    assertThat(content)
        .contains("v1,16nTrJofVUP1fmPZadIRyOyQcdlPgblX/ZCzXSM4BPc=")
        .contains("v1,2p98YlZF9tFBn6BvFh/QzxANxb+pXs80YrQfw+U01L0=")
        .contains("whsec_AQIDBAUGBwgJCgsMDQ4PEBESExQVFhcYGRobHB0eHyA=")
        .contains("-macopt hexkey:");
  }

  // ==================== STRUCTURE TESTS ====================

  @ParameterizedTest
  @ValueSource(
      strings = {
        "## 1. Delivery request",
        "## 2. Headers",
        "## 3. Body envelope",
        "## 4. Signing secret",
        "## 5. Verifying a signature",
        "## 6. Replay protection",
        "## 7. Retries and duplicates",
        "## 8. Known-answer vectors",
        "## 9. Verification examples",
        "## 10. Standard Webhooks compatibility"
      })
  void givenReceiverDocumentation_whenRead_thenContainsEveryRequiredSection(String heading) {
    // Given
    String content = document;

    // When / Then
    assertThat(content.lines()).contains(heading);
  }
}
