package com.hookrelay.delivery.execution;

import com.hookrelay.delivery.transport.TransportException;
import com.hookrelay.delivery.transport.TransportResult;
import com.hookrelay.delivery.transport.WebhookTransport;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * Records, client side, the name of the thread that calls {@code send}, then delegates to the real
 * transport unchanged (invariant INV-7).
 *
 * <p>The name is taken in the caller's thread before any I/O, so it identifies the thread that
 * performs the webhook HTTP request. The receiver's handler threads cannot provide this evidence:
 * they belong to the receiver, so an assertion on them could never fail.
 */
final class ThreadRecordingTransport implements WebhookTransport {

  private final WebhookTransport delegate;
  private final List<String> threadNames = new CopyOnWriteArrayList<>();

  ThreadRecordingTransport(WebhookTransport delegate) {
    this.delegate = delegate;
  }

  @Override
  public TransportResult send(String url, byte[] body) throws TransportException {
    threadNames.add(Thread.currentThread().getName());
    return delegate.send(url, body);
  }

  @Override
  public TransportResult send(String url, byte[] body, Map<String, String> headers)
      throws TransportException {
    threadNames.add(Thread.currentThread().getName());
    return delegate.send(url, body, headers);
  }

  /** Names of the calling threads, one entry per send, in call order. */
  List<String> threadNames() {
    return List.copyOf(threadNames);
  }

  void clear() {
    threadNames.clear();
  }
}
