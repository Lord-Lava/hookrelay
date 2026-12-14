package com.hookrelay.testsupport.tls;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.hookrelay.testsupport.Tags;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.net.BindException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import javax.net.ssl.SNIHostName;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLSocket;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * Proves the loopback TLS receiver over real TLS on 127.0.0.1 with the JDK {@link HttpClient} and
 * raw {@link SSLSocket}s. Clients trust only the generated test certificates.
 */
class TlsReceiverTest {

  private static final Duration AWAIT = Duration.ofSeconds(5);

  private TlsReceiver receiver;
  private HttpClient client;

  @BeforeEach
  void startReceiver() {
    receiver = TlsReceiver.start();
    client =
        HttpClient.newBuilder()
            .sslContext(TestCertificates.clientSslContext())
            .version(HttpClient.Version.HTTP_1_1)
            .connectTimeout(Duration.ofSeconds(5))
            .build();
  }

  @AfterEach
  void stopReceiver() {
    client.close();
    receiver.close();
  }

  // ==================== RECORDING TESTS ====================

  @Test
  void givenReceiverOnEphemeralPort_whenClientPostsEncodedPath_thenRecordsRawPathHeadersAndBody()
      throws Exception {
    // Given
    URI uri = URI.create(receiver.loopbackUrl("/tenants/acme%2Fprod/hook?token=a%26b"));
    HttpRequest request =
        HttpRequest.newBuilder(uri)
            .timeout(AWAIT)
            .header("Content-Type", "application/json")
            .header("webhook-id", "msg_2Kq")
            .POST(HttpRequest.BodyPublishers.ofString("{\"amount\":4999}"))
            .build();

    // When
    HttpResponse<String> response = client.send(request, HttpResponse.BodyHandlers.ofString());

    // Then
    assertThat(receiver.port()).isPositive().isNotEqualTo(443);
    assertThat(response.statusCode()).isEqualTo(204);
    RecordedRequest recorded = receiver.awaitRequests(1, AWAIT).getFirst();
    assertThat(recorded.method()).isEqualTo("POST");
    assertThat(recorded.requestTarget()).isEqualTo("/tenants/acme%2Fprod/hook?token=a%26b");
    assertThat(recorded.httpVersion()).isEqualTo("HTTP/1.1");
    assertThat(recorded.rawPath()).isEqualTo("/tenants/acme%2Fprod/hook");
    assertThat(recorded.rawQuery()).isEqualTo("token=a%26b");
    assertThat(recorded.firstHeader("Webhook-Id")).contains("msg_2Kq");
    assertThat(recorded.firstHeader("content-type")).contains("application/json");
    assertThat(recorded.bodyAsString()).isEqualTo("{\"amount\":4999}");
    assertThat(recorded.tlsProtocol()).isEqualTo("TLSv1.3");
    assertThat(recorded.remoteAddress().getAddress()).isEqualTo(loopback());
    assertThat(recorded.remoteAddress().getPort()).isNotEqualTo(receiver.port());
  }

  @Test
  void givenClientSendingSni_whenHandshakeCompletes_thenReceiverRecordsReceiverTestServerName()
      throws Exception {
    // Given
    String requestLine = "GET /sni-probe HTTP/1.1";

    // When
    String statusLine = exchangeOverSniSocket(requestLine);

    // Then
    assertThat(statusLine).startsWith("HTTP/1.1 204");
    RecordedRequest recorded = receiver.awaitRequests(1, AWAIT).getFirst();
    assertThat(recorded.rawPath()).isEqualTo("/sni-probe");
    assertThat(recorded.sniNames()).containsExactly(TlsReceiver.HOSTNAME);
    assertThat(receiver.handshakeServerNames()).containsExactly(TlsReceiver.HOSTNAME);
  }

  // ==================== SCRIPTED RESPONSE TESTS ====================

  @Test
  void givenSlowDripScript_whenClientReadsBody_thenChunksArriveAfterConfiguredDelays()
      throws Exception {
    // Given
    Duration delay = Duration.ofMillis(150);
    byte[] body = "chunk-1|chunk-2|chunk-3|chunk-4|".getBytes(StandardCharsets.US_ASCII);
    int chunk = 8;
    receiver.script().enqueue(ScriptedResponse.slowDrip(body, chunk, delay));
    HttpRequest request =
        HttpRequest.newBuilder(URI.create(receiver.loopbackUrl("/slow"))).timeout(AWAIT).build();

    // When
    long sentAt = System.nanoTime();
    HttpResponse<InputStream> response =
        client.send(request, HttpResponse.BodyHandlers.ofInputStream());
    byte[] first = new byte[body.length];
    int firstRead;
    byte[] rest;
    try (InputStream input = response.body()) {
      firstRead = input.read(first);
      rest = input.readAllBytes();
    }
    Duration elapsed = Duration.ofNanos(System.nanoTime() - sentAt);

    // Then
    assertThat(response.statusCode()).isEqualTo(200);
    assertThat(firstRead).isBetween(1, chunk);
    byte[] received = new byte[firstRead + rest.length];
    System.arraycopy(first, 0, received, 0, firstRead);
    System.arraycopy(rest, 0, received, firstRead, rest.length);
    assertThat(received).isEqualTo(body);
    int pauses = body.length / chunk - 1;
    assertThat(elapsed).isGreaterThanOrEqualTo(delay.multipliedBy(pauses));
  }

  @Test
  void givenPathScripts_whenRequestsArriveForSeveralPaths_thenEachPathIsAnsweredFromItsOwnScript()
      throws Exception {
    // Given
    receiver.script("/gone").defaultResponse(ScriptedResponse.status(410));
    receiver.script("/hook").enqueue(ScriptedResponse.status(503));
    receiver.script().defaultResponse(ScriptedResponse.status(202));

    // When
    List<Integer> statuses =
        List.of(
            post("/gone?attempt=1"), post("/hook"), post("/hook"), post("/other"), post("/gone"));

    // Then
    assertThat(statuses).containsExactly(410, 503, 204, 202, 410);
    assertThat(receiver.script("/gone")).isSameAs(receiver.script("/gone"));
    assertThat(receiver.requests())
        .extracting(RecordedRequest::requestTarget)
        .containsExactly("/gone?attempt=1", "/hook", "/hook", "/other", "/gone");
  }

  @Test
  void givenHeldScript_whenRequestArrives_thenRecordedAtOnceAndAnsweredOnlyAfterRelease()
      throws Exception {
    // Given
    CountDownLatch release = new CountDownLatch(1);
    receiver.script("/held").enqueue(ScriptedResponse.status(200).heldUntil(release));
    HttpRequest request =
        HttpRequest.newBuilder(URI.create(receiver.loopbackUrl("/held")))
            .timeout(AWAIT)
            .POST(HttpRequest.BodyPublishers.ofString("{}"))
            .build();

    // When
    CompletableFuture<HttpResponse<Void>> response =
        client.sendAsync(request, HttpResponse.BodyHandlers.discarding());
    List<RecordedRequest> whileHeld = receiver.awaitRequests(1, AWAIT);
    boolean answeredBeforeRelease = response.isDone();
    release.countDown();

    // Then
    assertThat(whileHeld).singleElement().extracting(RecordedRequest::rawPath).isEqualTo("/held");
    assertThat(answeredBeforeRelease).isFalse();
    assertThat(response.get(AWAIT.toMillis(), TimeUnit.MILLISECONDS).statusCode()).isEqualTo(200);
    assertThat(post("/held")).isEqualTo(204);
  }

  @Test
  void givenHeldScript_whenReceiverCloses_thenHeldRequestEndsWithoutAnswer() {
    // Given
    receiver.script().enqueue(ScriptedResponse.ok().heldUntil(new CountDownLatch(1)));
    HttpRequest request =
        HttpRequest.newBuilder(URI.create(receiver.loopbackUrl("/held-forever")))
            .timeout(AWAIT)
            .POST(HttpRequest.BodyPublishers.ofString("{}"))
            .build();
    CompletableFuture<HttpResponse<Void>> response =
        client.sendAsync(request, HttpResponse.BodyHandlers.discarding());
    receiver.awaitRequests(1, AWAIT);

    // When: close() fails if a handler is still running 10 s later
    receiver.close();

    // Then
    assertThatThrownBy(() -> response.get(AWAIT.toMillis(), TimeUnit.MILLISECONDS))
        .isInstanceOf(ExecutionException.class)
        .hasCauseInstanceOf(IOException.class);
  }

  @Test
  void givenChunkedScript_whenRequested_thenBodyArrivesChunkedWithoutContentLength()
      throws Exception {
    // Given
    String body = "chunked-body-of-the-receiver";
    receiver
        .script()
        .enqueue(ScriptedResponse.status(503).withBody(body).withChunkedTransferEncoding());
    HttpRequest request =
        HttpRequest.newBuilder(URI.create(receiver.loopbackUrl("/chunked"))).timeout(AWAIT).build();

    // When
    HttpResponse<String> response = client.send(request, HttpResponse.BodyHandlers.ofString());

    // Then
    assertThat(response.statusCode()).isEqualTo(503);
    assertThat(response.headers().firstValue("Transfer-Encoding")).contains("chunked");
    assertThat(response.headers().firstValue("Content-Length")).isEmpty();
    assertThat(response.body()).isEqualTo(body);
  }

  @Test
  void givenRedirectScript_whenRequested_thenReturns302WithLocationAndIsRecorded()
      throws Exception {
    // Given
    String location = "https://169.254.169.254/latest/meta-data/";
    receiver.script().enqueue(ScriptedResponse.redirect(location));
    HttpRequest request =
        HttpRequest.newBuilder(URI.create(receiver.loopbackUrl("/moved")))
            .timeout(AWAIT)
            .POST(HttpRequest.BodyPublishers.ofString("{}"))
            .build();

    // When
    HttpResponse<String> response = client.send(request, HttpResponse.BodyHandlers.ofString());

    // Then
    assertThat(response.statusCode()).isEqualTo(302);
    assertThat(response.headers().firstValue("Location")).contains(location);
    assertThat(receiver.awaitRequests(1, AWAIT))
        .singleElement()
        .extracting(RecordedRequest::rawPath)
        .isEqualTo("/moved");
  }

  @Test
  void givenDropConnectionScript_whenRequested_thenClientObservesIOException() {
    // Given
    receiver.script().enqueue(ScriptedResponse.dropConnection());
    HttpRequest request =
        HttpRequest.newBuilder(URI.create(receiver.loopbackUrl("/drop")))
            .timeout(AWAIT)
            .POST(HttpRequest.BodyPublishers.ofString("{}"))
            .build();

    // When / Then
    assertThatThrownBy(() -> client.send(request, HttpResponse.BodyHandlers.ofString()))
        .isInstanceOf(IOException.class)
        .isNotInstanceOf(HttpTimeoutException.class);
    assertThat(receiver.awaitRequests(1, AWAIT))
        .singleElement()
        .extracting(RecordedRequest::rawPath)
        .isEqualTo("/drop");
  }

  @Test
  void givenHeaderDelayScript_whenClientHasShorterResponseTimeout_thenClientTimesOut() {
    // Given
    receiver.script().enqueue(ScriptedResponse.ok().withHeaderDelay(Duration.ofSeconds(10)));
    HttpRequest request =
        HttpRequest.newBuilder(URI.create(receiver.loopbackUrl("/stall")))
            .timeout(Duration.ofMillis(300))
            .POST(HttpRequest.BodyPublishers.ofString("{}"))
            .build();

    // When / Then
    assertThatThrownBy(() -> client.send(request, HttpResponse.BodyHandlers.ofString()))
        .isInstanceOf(HttpTimeoutException.class);
    assertThat(receiver.awaitRequests(1, AWAIT))
        .singleElement()
        .extracting(RecordedRequest::rawPath)
        .isEqualTo("/stall");
  }

  // ==================== LIFECYCLE TESTS ====================

  @Test
  void givenReceiverStarted_whenRunningPortsQueried_thenContainsBoundPortUntilClosed() {
    // Given
    TlsReceiver second = TlsReceiver.start();
    int port = second.port();

    // When
    boolean listedWhileRunning = TlsReceiver.runningPorts().contains(port);
    second.close();
    second.close();

    // Then
    assertThat(listedWhileRunning).isTrue();
    assertThat(TlsReceiver.runningPorts()).doesNotContain(port).contains(receiver.port());
  }

  @Test
  void givenAddressAlreadyBound_whenStartOnSameAddress_thenFailsFast() {
    // Given
    InetSocketAddress taken = new InetSocketAddress(loopback(), receiver.port());

    // When / Then
    assertThatThrownBy(() ->
            TlsReceiver.start(
                TestCertificates.receiverKeyStore(), TestCertificates.keyStorePassword(), taken))
        .isInstanceOf(UncheckedIOException.class)
        .hasCauseInstanceOf(BindException.class);
  }

  @Test
  @Tag(Tags.E2E)
  void givenReceiverStarted_whenClientConnectsWithSni_thenAcceptsTlsConnectionForReceiverTest()
      throws Exception {
    // Given
    receiver.script().enqueue(ScriptedResponse.status(200).withBody("accepted"));

    // When
    String statusLine = exchangeOverSniSocket("POST /e2e/handshake HTTP/1.1");

    // Then
    assertThat(statusLine).startsWith("HTTP/1.1 200");
    RecordedRequest recorded = receiver.awaitRequests(1, AWAIT).getFirst();
    assertThat(recorded.sniNames()).containsExactly(TlsReceiver.HOSTNAME);
    assertThat(recorded.tlsProtocol()).isIn("TLSv1.3", "TLSv1.2");
  }

  /**
   * Connects to 127.0.0.1 with SNI {@code receiver.test} and HTTPS endpoint identification (so the
   * certificate's DNS SAN is verified), sends one request and returns the status line.
   */
  private String exchangeOverSniSocket(String requestLine) throws IOException {
    try (SSLSocket socket =
        (SSLSocket)
            TestCertificates.clientSslContext()
                .getSocketFactory()
                .createSocket(loopback(), receiver.port())) {
      SSLParameters parameters = socket.getSSLParameters();
      parameters.setServerNames(List.of(new SNIHostName(TlsReceiver.HOSTNAME)));
      parameters.setEndpointIdentificationAlgorithm("HTTPS");
      socket.setSSLParameters(parameters);
      socket.setSoTimeout((int) AWAIT.toMillis());
      socket.startHandshake();
      OutputStream output = socket.getOutputStream();
      output.write(
          (requestLine
                  + "\r\nHost: "
                  + TlsReceiver.HOSTNAME
                  + "\r\nContent-Length: 0\r\nConnection: close\r\n\r\n")
              .getBytes(StandardCharsets.US_ASCII));
      output.flush();
      BufferedReader reader =
          new BufferedReader(
              new InputStreamReader(socket.getInputStream(), StandardCharsets.US_ASCII));
      return reader.readLine();
    }
  }

  /** Posts {@code {}} to {@code target} on the loopback URL and returns the status code. */
  private int post(String target) throws IOException, InterruptedException {
    HttpRequest request =
        HttpRequest.newBuilder(URI.create(receiver.loopbackUrl(target)))
            .timeout(AWAIT)
            .POST(HttpRequest.BodyPublishers.ofString("{}"))
            .build();
    return client.send(request, HttpResponse.BodyHandlers.discarding()).statusCode();
  }

  private static InetAddress loopback() {
    return InetAddress.ofLiteral("127.0.0.1");
  }
}
