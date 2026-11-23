package com.hookrelay.testsupport.dns;

import com.hookrelay.security.ssrf.DnsResolver;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Collectors;

/**
 * Deterministic {@link DnsResolver} for tests: a fixed host table, no real DNS.
 *
 * <p>Unknown hosts fail with {@link UnknownHostException} so a test can never reach the real
 * resolver. Every lookup is counted per host, which lets tests assert single resolution.
 */
public final class StaticDnsResolver implements DnsResolver {

  public static final String RECEIVER_HOST = "receiver.test";
  public static final String OTHER_HOST = "other.test";

  private static final InetAddress IPV4_LOOPBACK = InetAddress.ofLiteral("127.0.0.1");

  private final Map<String, List<InetAddress>> answers;
  private final Map<String, AtomicInteger> lookups = new ConcurrentHashMap<>();

  /**
   * Creates a resolver with a fixed host table.
   *
   * @param answers host name (case-insensitive) to its DNS answers
   */
  public StaticDnsResolver(Map<String, List<InetAddress>> answers) {
    this.answers =
        answers.entrySet().stream()
            .collect(
                Collectors.toUnmodifiableMap(
                    entry -> normalize(entry.getKey()), entry -> List.copyOf(entry.getValue())));
  }

  /** Resolver mapping {@value #RECEIVER_HOST} and {@value #OTHER_HOST} to {@code 127.0.0.1}. */
  public static StaticDnsResolver loopbackReceivers() {
    return new StaticDnsResolver(
        Map.of(RECEIVER_HOST, List.of(IPV4_LOOPBACK), OTHER_HOST, List.of(IPV4_LOOPBACK)));
  }

  @Override
  public InetAddress[] resolve(String host) throws UnknownHostException {
    String key = normalize(host);
    lookups.computeIfAbsent(key, ignored -> new AtomicInteger()).incrementAndGet();
    List<InetAddress> answer = answers.get(key);
    if (answer == null) {
      throw new UnknownHostException("Test DNS has no record for " + host);
    }
    return answer.toArray(InetAddress[]::new);
  }

  /** Returns how many times {@code host} was resolved (case-insensitive). */
  public int lookups(String host) {
    AtomicInteger count = lookups.get(normalize(host));
    return count == null ? 0 : count.get();
  }

  /** Resets every lookup counter. */
  public void resetLookups() {
    lookups.clear();
  }

  private static String normalize(String host) {
    return host == null ? "" : host.toLowerCase(Locale.ROOT);
  }
}
