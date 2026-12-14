package com.hookrelay.common;

/**
 * The backend's brand value: the one place to change at a rebrand.
 *
 * <p>The product name is provisional (maintainer decision 72), so every backend value derived from
 * it reads this constant instead of spelling the name. Today one wire value does: the {@code
 * User-Agent} of every webhook delivery ({@code SsrfSafeWebhookTransport.USER_AGENT}). A
 * cross-surface brand registry does not exist yet (marketing step MW.1); until it does, a rebrand
 * changes this constant together with the documentation site's {@code docs-site/src/brand.ts}, and
 * the documentation tests fail until the contract texts that quote the User-Agent ({@code
 * docs/openapi.yaml}, {@code docs/receiving-webhooks.md}) follow.
 *
 * <p>It is a constant, not a configuration property: the User-Agent is part of the receiver
 * contract, so a deployment must not change it.
 */
public final class Brand {

  /** The product name as it appears in wire values. */
  public static final String PRODUCT_NAME = "HookRelay";

  private Brand() {}
}
