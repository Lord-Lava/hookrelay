package com.hookrelay.security.ssrf;

import java.io.Serial;

/**
 * An SSRF rejection caused by the destination address (a literal host or a DNS answer), as opposed
 * to a rule on the URL's scheme, port, credentials or host name. It carries the bounded {@link
 * SsrfAddressClass} of the address, never the address itself; the message stays generic.
 */
public class SsrfAddressRejectedException extends SsrfValidationException {
  @Serial private static final long serialVersionUID = 1L;

  private final SsrfAddressClass addressClass;

  public SsrfAddressRejectedException(SsrfAddressClass addressClass) {
    super("URL host is not allowed");
    this.addressClass = addressClass;
  }

  /** The class of the rejected address. */
  public SsrfAddressClass addressClass() {
    return addressClass;
  }
}
