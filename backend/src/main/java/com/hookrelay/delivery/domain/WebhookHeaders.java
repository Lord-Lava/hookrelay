package com.hookrelay.delivery.domain;

import java.util.List;

/**
 * Names of the request headers that carry a delivery's Standard Webhooks signature (ADR-015): the
 * receiver contract of {@code docs/receiving-webhooks.md} and of {@code webhooks.eventDelivered} in
 * {@code docs/openapi.yaml}.
 */
public final class WebhookHeaders {

  /** The delivery ID, stable across attempts and replays; the receiver's deduplication key. */
  public static final String ID = "webhook-id";

  /** Unix time in seconds at which the attempt was signed. */
  public static final String TIMESTAMP = "webhook-timestamp";

  /** Space-separated {@code v1,<base64>} signature items. */
  public static final String SIGNATURE = "webhook-signature";

  /** The three signing headers, in signing order. */
  public static final List<String> ALL = List.of(ID, TIMESTAMP, SIGNATURE);

  private WebhookHeaders() {}
}
