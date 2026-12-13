package com.hookrelay.docs;

import static org.assertj.core.api.Assertions.assertThat;

import com.hookrelay.delivery.transport.WebhookTransportProperties;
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

  // ==================== RESPONSE BODY TESTS ====================

  @Test
  void givenDeliveryRequestSection_whenRead_thenStatesTheBodyCapAndNoStoredBody() {
    // Given: the transport's response-body cap, in KiB (WebhookTransportPropertiesTest keeps the
    // packaged application.yml equal to this default), and section 1 on one line
    long capKib =
        new WebhookTransportProperties(null, null, null, 0, 0, 0).maxResponseBodyBytes() / 1024;
    String section =
        document
            .substring(
                document.indexOf("## 1. Delivery request"), document.indexOf("## 2. Headers"))
            .replaceAll("\\s+", " ");

    // When / Then: the cap is the transport's, the rest is read and discarded, the body is never
    // stored, and nothing says it is kept (the section said "keeps ... as a diagnostic preview"
    // although no attempt stores one)
    assertThat(section)
        .contains("holds at most the first " + capKib + " KiB in memory until the attempt ends")
        .contains("discards the rest as it reads")
        .contains("stores none of it")
        .doesNotContainIgnoringCase("preview")
        .doesNotContainIgnoringCase("keeps");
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
