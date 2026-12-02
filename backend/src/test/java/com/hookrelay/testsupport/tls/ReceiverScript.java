package com.hookrelay.testsupport.tls;

import java.util.List;
import java.util.Objects;
import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;

/**
 * FIFO of scripted replies for a {@link TlsReceiver}; once the queue is empty, every request gets
 * the default response ({@link ScriptedResponse#ok()} unless changed). Thread-safe.
 */
public final class ReceiverScript {

  private final Queue<ScriptedResponse> queue = new ConcurrentLinkedQueue<>();
  private volatile ScriptedResponse defaultResponse = ScriptedResponse.ok();

  /** Appends replies, consumed one per request in order. */
  public ReceiverScript enqueue(ScriptedResponse... responses) {
    queue.addAll(List.of(responses));
    return this;
  }

  /** Sets the reply used when no scripted reply is queued. */
  public ReceiverScript defaultResponse(ScriptedResponse response) {
    defaultResponse = Objects.requireNonNull(response, "response");
    return this;
  }

  /** Discards queued replies and restores the {@link ScriptedResponse#ok()} default. */
  public void reset() {
    queue.clear();
    defaultResponse = ScriptedResponse.ok();
  }

  ScriptedResponse next() {
    ScriptedResponse scripted = queue.poll();
    return scripted == null ? defaultResponse : scripted;
  }
}
