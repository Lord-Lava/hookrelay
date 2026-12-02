package com.hookrelay.delivery.application;

import java.io.Serial;

/**
 * The delivery's endpoint is disabled, so it cannot be replayed now. Mapped to {@code 409}: the
 * request is valid, the endpoint's state is the obstacle (ruling X-14).
 */
public class EndpointDisabledException extends RuntimeException {
  @Serial private static final long serialVersionUID = 1L;

  public EndpointDisabledException() {
    super("The delivery's endpoint is disabled; enable it before replaying");
  }
}
