package com.hookrelay.docs;

import static org.assertj.core.api.Assertions.assertThat;

import com.hookrelay.delivery.transport.SsrfSafeWebhookTransport;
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
  void givenDeliveryRequestSection_whenRead_thenStatesTheReadStopsAtTheCapAndNoBodyIsDecoded() {
    // Given: the transport's response-body cap, in KiB (WebhookTransportPropertiesTest keeps the
    // packaged application.yml equal to this default), and section 1 on one line
    long capKib =
        new WebhookTransportProperties(null, null, null, 0, 0, 0).maxResponseBodyBytes() / 1024;
    String section =
        document
            .substring(
                document.indexOf("## 1. Delivery request"), document.indexOf("## 2. Headers"))
            .replaceAll("\\s+", " ");

    // When / Then: the cap is the transport's, reading stops there, the body is never decoded or
    // stored, and nothing says it is kept or read to its end (the section said "keeps ... as a
    // diagnostic preview", then "discards the rest as it reads" while closing drained a long body)
    assertThat(section)
        .contains("holds at most the first " + capKib + " KiB in memory until the attempt ends")
        .contains("stops reading after " + capKib + " KiB")
        .contains("stores none of it")
        .contains("no `Accept-Encoding` header")
        .contains("never decodes a response body")
        .doesNotContainIgnoringCase("discards")
        .doesNotContainIgnoringCase("preview")
        .doesNotContainIgnoringCase("keeps");
  }

  // ==================== REQUEST AND RESPONSE HEAD TESTS ====================

  @Test
  void givenDeliveryRequestSection_whenRead_thenStatesTheUserAgentConnectionCloseAndHeadLimits() {
    // Given: section 1 on one line
    String section = section("## 1. Delivery request", "## 2. Headers");

    // When / Then: the values are the transport's own, so a rebrand or a new limit that leaves
    // this contract behind fails here; the limits are those of the response head, a refused head
    // is not read in part, and a chunked body's lines and trailers fail the body read instead
    assertThat(section)
        .contains("`User-Agent: " + SsrfSafeWebhookTransport.USER_AGENT + "`")
        .contains("`Connection: close`")
        .contains("accepts a response head")
        .contains(
            "at most " + SsrfSafeWebhookTransport.MAX_RESPONSE_HEADER_FIELDS + " header fields")
        .contains("at most " + SsrfSafeWebhookTransport.MAX_RESPONSE_LINE_BYTES + " bytes")
        .contains("`TRANSPORT_FAILURE`")
        .contains("trailer fields")
        .contains("`RESPONSE_READ_FAILED`")
        .doesNotContain("reads at most");
  }

  @Test
  void givenRetriesSection_whenRead_thenRetryAfterCountsEvenWhenTheBodyIsNotRead() {
    // Given
    String section = section("## 7. Retries and duplicates", "## 8. Known-answer vectors");

    // When / Then: the transport keeps the hint of the headers when the body read fails or
    // outlasts the deadline (maintainer decision 90)
    assertThat(section)
        .contains(
            "also when the response body after it cannot be read or is cut off by the deadline");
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

  // ==================== HELPERS ====================

  /** The text from {@code heading} up to {@code nextHeading}, on one line. */
  private String section(String heading, String nextHeading) {
    int start = document.indexOf(heading);
    int end = document.indexOf(nextHeading);
    assertThat(start).as("heading %s", heading).isNotNegative();
    assertThat(end).as("heading %s after %s", nextHeading, heading).isGreaterThan(start);
    return document.substring(start, end).replaceAll("\\s+", " ");
  }
}
