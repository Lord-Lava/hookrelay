package com.hookrelay.endpoint.application;

import com.hookrelay.common.InvalidRequestException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.Locale;

/**
 * Applied after security validation; preserves path/query bytes and case.
 *
 * <p>The one URL length rule: the canonical URL must not exceed {@link #MAX_URL_BYTES} UTF-8 bytes.
 * The request DTOs' {@code @Size(max = 2048)} and the OpenAPI {@code maxLength: 2048} are a cheaper
 * character pre-check of the same number; this byte check is authoritative. {@code
 * ck_delivery_destination} (V15) admits the same number of bytes in {@code
 * deliveries.destination_url}, so every endpoint URL can be fanned out, retargeted and replayed to;
 * {@code EndpointLifecycleIntegrationTest} pins the two limits together.
 */
public final class EndpointUrls {

  /** Most UTF-8 bytes of an endpoint URL in canonical form. */
  public static final int MAX_URL_BYTES = 2048;

  private EndpointUrls() {}

  static String canonical(String url) {
    URI uri = URI.create(url);
    String host = uri.getHost().toLowerCase(Locale.ROOT);
    if (host.endsWith(".")) host = host.substring(0, host.length() - 1);
    String path = uri.getRawPath();
    String canonical =
        "https://"
            + host
            + (path == null || path.isEmpty() ? "/" : path)
            + (uri.getRawQuery() == null ? "" : "?" + uri.getRawQuery());
    if (canonical.getBytes(StandardCharsets.UTF_8).length > MAX_URL_BYTES) {
      throw new InvalidRequestException(
          "url must not exceed " + MAX_URL_BYTES + " UTF-8 bytes in canonical form");
    }
    return canonical;
  }
}
