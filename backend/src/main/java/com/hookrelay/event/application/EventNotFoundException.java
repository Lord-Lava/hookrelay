package com.hookrelay.event.application;

import java.io.Serial;

/**
 * The event does not exist in the caller's project: it was never accepted there, belongs to another
 * project, or the retention job has deleted it. Mapped to {@code 404}; the detail is a fixed
 * sentence, so an unknown and a foreign id are indistinguishable.
 */
public class EventNotFoundException extends RuntimeException {
  @Serial private static final long serialVersionUID = 1L;

  public EventNotFoundException() {
    super("Event not found");
  }
}
