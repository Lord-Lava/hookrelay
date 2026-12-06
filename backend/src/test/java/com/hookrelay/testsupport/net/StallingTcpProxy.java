package com.hookrelay.testsupport.net;

import com.hookrelay.testsupport.concurrency.BoundedShutdown;
import java.io.Closeable;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * A loopback TCP proxy that forwards byte for byte, except that it holds back the first client
 * message of each connection that contains a given text for a fixed time: to the client this looks
 * exactly like a server that answers that statement late.
 *
 * <p>Used to characterise the connection pool's first-connection setup against a stalled database
 * (v0.1.1, {@code ConnectionPoolFirstConnectionStallIntegrationTest}). Bounded: at most {@value
 * #MAX_CONNECTIONS} proxied connections (later ones are closed at once), one accept thread and two
 * pump threads per connection from a fixed pool. {@link #close()} releases a held message without
 * forwarding it, closes every socket and stops the threads within a bound.
 */
public final class StallingTcpProxy implements AutoCloseable {

  /** Connections the proxy forwards at the same time; further connections are closed. */
  public static final int MAX_CONNECTIONS = 4;

  private static final Duration SHUTDOWN_BOUND = Duration.ofSeconds(5);

  private final InetSocketAddress upstream;
  private final byte[] marker;
  private final Duration stall;
  private final ServerSocket server;
  private final ExecutorService threads = Executors.newFixedThreadPool(1 + 2 * MAX_CONNECTIONS);
  private final List<Socket> sockets = new CopyOnWriteArrayList<>();
  private final CountDownLatch closing = new CountDownLatch(1);
  private final AtomicInteger accepted = new AtomicInteger();
  private final AtomicInteger stalls = new AtomicInteger();

  private StallingTcpProxy(InetSocketAddress upstream, String marker, Duration stall)
      throws IOException {
    this.upstream = upstream;
    this.marker = marker.getBytes(StandardCharsets.UTF_8);
    this.stall = stall;
    this.server = new ServerSocket(0, MAX_CONNECTIONS, InetAddress.getLoopbackAddress());
    threads.execute(this::acceptLoop);
  }

  /**
   * Starts a proxy on an ephemeral loopback port.
   *
   * @param marker text whose first occurrence in a connection's client-to-server bytes is held
   * @param stall how long that message is held before it is forwarded
   */
  public static StallingTcpProxy start(
      String upstreamHost, int upstreamPort, String marker, Duration stall) throws IOException {
    return new StallingTcpProxy(new InetSocketAddress(upstreamHost, upstreamPort), marker, stall);
  }

  /** The loopback port clients connect to. */
  public int port() {
    return server.getLocalPort();
  }

  /** Client connections accepted so far, including refused ones beyond the bound. */
  public int connectionsAccepted() {
    return accepted.get();
  }

  /** How many times a message containing the marker was held. */
  public int stallsApplied() {
    return stalls.get();
  }

  @Override
  public void close() {
    closing.countDown();
    try {
      closeQuietly(server);
      sockets.forEach(StallingTcpProxy::closeQuietly);
      BoundedShutdown.stopOrFail(threads, SHUTDOWN_BOUND);
    } finally {
      // A connection accepted just before the server socket closed may register after the sweep
      // above; acceptLoop closes it itself (it re-checks closing), and this sweep repeats it.
      sockets.forEach(StallingTcpProxy::closeQuietly);
    }
  }

  private void acceptLoop() {
    while (closing.getCount() > 0) {
      Socket client;
      try {
        client = server.accept();
      } catch (IOException closed) {
        return;
      }
      if (accepted.incrementAndGet() > MAX_CONNECTIONS) {
        closeQuietly(client);
        continue;
      }
      Socket target = new Socket();
      sockets.add(client);
      sockets.add(target);
      // close() counts down before it closes the registered sockets, so either its sweep sees these
      // two or this check sees the count down: a connection accepted during close() never stays
      // open.
      if (closing.getCount() == 0) {
        closeQuietly(client);
        closeQuietly(target);
        return;
      }
      try {
        target.connect(upstream, (int) SHUTDOWN_BOUND.toMillis());
        threads.execute(() -> pump(client, target, true));
        threads.execute(() -> pump(target, client, false));
      } catch (IOException | RejectedExecutionException unavailable) {
        closeQuietly(client);
        closeQuietly(target);
      }
    }
  }

  private void pump(Socket from, Socket to, boolean clientToServer) {
    byte[] buffer = new byte[16 * 1024];
    byte[] tail = new byte[0];
    boolean held = false;
    try (InputStream in = from.getInputStream();
        OutputStream out = to.getOutputStream()) {
      int read;
      while ((read = in.read(buffer)) >= 0) {
        if (clientToServer && !held) {
          byte[] window = concat(tail, buffer, read);
          if (indexOf(window, marker) >= 0) {
            held = true;
            stalls.incrementAndGet();
            // The stimulus, not a wait of the test: the statement reaches the server late.
            if (closing.await(stall.toMillis(), TimeUnit.MILLISECONDS)) {
              return;
            }
          } else {
            tail =
                Arrays.copyOfRange(
                    window, Math.max(0, window.length - marker.length), window.length);
          }
        }
        out.write(buffer, 0, read);
        out.flush();
      }
    } catch (IOException closed) {
      // A proxied connection ends with either peer; the other side is closed below.
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
    } finally {
      closeQuietly(from);
      closeQuietly(to);
    }
  }

  private static byte[] concat(byte[] head, byte[] buffer, int length) {
    byte[] joined = Arrays.copyOf(head, head.length + length);
    System.arraycopy(buffer, 0, joined, head.length, length);
    return joined;
  }

  private static int indexOf(byte[] data, byte[] pattern) {
    outer:
    for (int start = 0; start <= data.length - pattern.length; start++) {
      for (int offset = 0; offset < pattern.length; offset++) {
        if (data[start + offset] != pattern[offset]) {
          continue outer;
        }
      }
      return start;
    }
    return -1;
  }

  private static void closeQuietly(Closeable closeable) {
    try {
      closeable.close();
    } catch (IOException ignored) {
      // Teardown: nothing left to do with a socket that cannot be closed.
    }
  }
}
