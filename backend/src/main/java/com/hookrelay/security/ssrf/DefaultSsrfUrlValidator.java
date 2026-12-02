package com.hookrelay.security.ssrf;

import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.URI;
import java.net.UnknownHostException;
import java.util.Locale;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

/**
 * Registration policy only. Delivery must pin validated addresses at connection time.
 *
 * <p>Address and port rules come from the injected {@link SsrfAddressPolicy}; the convenience
 * constructors use the production {@link PublicInternetAddressPolicy}.
 */
@Service
public class DefaultSsrfUrlValidator implements SsrfUrlValidator {
  private final DnsResolver resolver;
  private final SsrfAddressPolicy addressPolicy;

  public DefaultSsrfUrlValidator() {
    this(InetAddress::getAllByName);
  }

  public DefaultSsrfUrlValidator(DnsResolver resolver) {
    this(resolver, new PublicInternetAddressPolicy());
  }

  @Autowired
  public DefaultSsrfUrlValidator(DnsResolver resolver, SsrfAddressPolicy addressPolicy) {
    this.resolver = resolver;
    this.addressPolicy = addressPolicy;
  }

  @Override
  public void validate(String url) {
    final URI uri;
    try {
      uri = URI.create(url);
    } catch (IllegalArgumentException | NullPointerException exception) {
      throw new SsrfValidationException("Malformed endpoint URL");
    }
    if (!"https".equalsIgnoreCase(uri.getScheme())) {
      throw new SsrfValidationException("URL scheme must be HTTPS");
    }
    if (uri.getRawUserInfo() != null) {
      throw new SsrfValidationException("URL credentials are not allowed");
    }
    if (uri.getFragment() != null)
      throw new SsrfValidationException("URL fragments are not allowed");
    if (uri.getPort() != -1 && !addressPolicy.isPortAllowed(uri.getPort())) {
      throw new SsrfValidationException("Only port 443 is allowed");
    }
    String host = uri.getHost();
    if (host == null || host.isBlank()) throw new SsrfValidationException("URL host is required");
    host = host.toLowerCase(Locale.ROOT);
    if (host.endsWith(".")) host = host.substring(0, host.length() - 1);
    if (host.startsWith("[")) host = host.substring(1, host.length() - 1);
    if (host.contains("%")) throw new SsrfValidationException("Scoped addresses are not allowed");
    // ofLiteral never resolves DNS. Java converts mapped IPv6 to Inet4Address, so reject
    // the original IPv6 spelling before that conversion can hide its address family.
    try {
      InetAddress literal = InetAddress.ofLiteral(host);
      if (host.contains(":") && literal instanceof Inet4Address) {
        throw new SsrfAddressRejectedException(SsrfAddressClass.RESERVED);
      }
      addressPolicy.validate(literal);
      return;
    } catch (IllegalArgumentException exception) {
      if (exception instanceof SsrfValidationException validation) throw validation;
    }
    if (host.equals("localhost")
        || host.endsWith(".localhost")
        || host.endsWith(".local")
        || host.endsWith(".internal")
        || host.equals("metadata.google.internal")) reject();
    final InetAddress[] addresses;
    try {
      addresses = resolver.resolve(host);
    } catch (UnknownHostException exception) {
      throw new SsrfValidationException("Unable to resolve endpoint hostname", exception);
    }
    if (addresses == null || addresses.length == 0) {
      throw new SsrfValidationException("Unable to resolve endpoint hostname");
    }
    for (InetAddress address : addresses) addressPolicy.validate(address);
  }

  private static void reject() {
    throw new SsrfValidationException("URL host is not allowed");
  }
}
