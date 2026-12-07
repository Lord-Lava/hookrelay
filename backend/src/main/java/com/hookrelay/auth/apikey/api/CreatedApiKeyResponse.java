package com.hookrelay.auth.apikey.api;

/**
 * The answer to a key's creation ({@code docs/openapi.yaml} schema {@code CreatedApiKey}): the only
 * response that ever contains the key's secret. {@link #toString()} never shows it.
 *
 * @param apiKey the new key's metadata
 * @param secret the whole key, {@code hr_live_<12 letters or digits>_<43 base64url characters>};
 *     shown once
 */
public record CreatedApiKeyResponse(ApiKeyResponse apiKey, String secret) {

  @Override
  public String toString() {
    return "CreatedApiKeyResponse[apiKey=" + apiKey.id() + ", secret=<redacted>]";
  }
}
