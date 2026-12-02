package com.hookrelay.delivery.application;

import java.io.Serial;

/**
 * The delivery does not exist in the caller's project, or its endpoint was deleted. Mapped to
 * {@code 404}; the detail is a fixed sentence, so it confirms nothing about other projects.
 */
public class DeliveryNotFoundException extends RuntimeException {
  @Serial private static final long serialVersionUID = 1L;

  public DeliveryNotFoundException() {
    super("Delivery not found");
  }
}
