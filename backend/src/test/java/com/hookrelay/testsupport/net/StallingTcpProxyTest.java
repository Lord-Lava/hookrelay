package com.hookrelay.testsupport.net;

import static org.assertj.core.api.Assertions.assertThat;

import com.hookrelay.testsupport.concurrency.BoundedShutdown;
import com.hookrelay.testsupport.time.Poll;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** Forwarding and teardown of {@link StallingTcpProxy} against a loopback echo server. */
class StallingTcpProxyTest {

  private static final Duration LONG_STALL = Duration.ofSeconds(30);
  private static final int READ_TIMEOUT_MILLIS = 5_000;

  private final ExecutorService echoThreads = Executors.newFixedThreadPool(1);
  private ServerSocket echo;
  private Future<?> echoTask;

  @BeforeEach
  void startEchoServer() throws IOException {
    echo = new ServerSocket(0, 1, InetAddress.getLoopbackAddress());
    echoTask =
        echoThreads.submit(() -> {
          try (Socket peer = echo.accept();
              InputStream in = peer.getInputStream();
              OutputStream out = peer.getOutputStream()) {
            in.transferTo(out);
          }
          return null;
        });
  }

  @AfterEach
  void stopEchoServer() throws IOException {
    echo.close();
    BoundedShutdown.stopOrFail(echoThreads, Duration.ofSeconds(5), echoTask);
  }

  // ==================== FORWARDING AND TEARDOWN TESTS ====================

  @Test
  void givenOpenProxiedConnection_whenProxyClosed_thenClientSeesTheConnectionEnd()
      throws IOException {
    // Given
    StallingTcpProxy proxy = startProxy();
    try (Socket client = connect(proxy)) {
      client.getOutputStream().write("ping".getBytes(StandardCharsets.UTF_8));
      assertThat(new String(client.getInputStream().readNBytes(4), StandardCharsets.UTF_8))
          .isEqualTo("ping");

      // When
      proxy.close();

      // Then
      assertThat(client.getInputStream().read()).isEqualTo(-1);
      assertThat(proxy.connectionsAccepted()).isEqualTo(1);
      assertThat(proxy.stallsApplied()).isZero();
    }
  }

  @Test
  void givenHeldMessage_whenProxyClosed_thenCloseReturnsWithoutWaitingForTheStall()
      throws IOException {
    // Given
    StallingTcpProxy proxy = startProxy();
    try (Socket client = connect(proxy)) {
      client.getOutputStream().write("HOLD".getBytes(StandardCharsets.UTF_8));
      Poll.until(
          Duration.ofSeconds(5), "the marker message held", () -> proxy.stallsApplied() == 1);

      // When
      long started = System.nanoTime();
      proxy.close();
      Duration closing = Duration.ofNanos(System.nanoTime() - started);

      // Then: the held bytes were dropped, not forwarded, and nothing waited for the stall
      assertThat(closing).isLessThan(LONG_STALL.dividedBy(3));
      assertThat(client.getInputStream().read()).isEqualTo(-1);
    }
  }

  // ==================== HELPERS ====================

  private StallingTcpProxy startProxy() throws IOException {
    return StallingTcpProxy.start("127.0.0.1", echo.getLocalPort(), "HOLD", LONG_STALL);
  }

  private static Socket connect(StallingTcpProxy proxy) throws IOException {
    Socket client = new Socket(InetAddress.getLoopbackAddress(), proxy.port());
    client.setSoTimeout(READ_TIMEOUT_MILLIS);
    return client;
  }
}
