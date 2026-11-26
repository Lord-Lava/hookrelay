package com.hookrelay.delivery.execution;

import com.hookrelay.delivery.application.RetryScheduler;
import com.hookrelay.security.ssrf.DnsResolver;
import com.hookrelay.security.ssrf.SsrfAddressPolicy;
import org.springframework.boot.ssl.SslBundles;

/**
 * What every {@link EngineInstance} of one scenario shares with the others: the PostgreSQL database
 * (each instance opens its own pool to it), the signing key the seeded endpoint secrets are
 * encrypted with, and the test seams of the transport. Nothing here holds state; all coordination
 * between instances goes through PostgreSQL, as it does between real instances.
 *
 * @param jdbcUrl JDBC URL of the scenario's schema on the shared PostgreSQL server
 * @param username database user
 * @param password database password
 * @param signingKey base64 AES-256 key generated for this scenario only
 * @param keyVersion version label of {@code signingKey}
 * @param dnsResolver test resolver mapping {@code receiver.test} to 127.0.0.1
 * @param addressPolicy production SSRF policy plus the running TLS receiver
 * @param sslBundles trust material for the receiver's test certificate
 * @param sslBundle name of the bundle in {@code sslBundles}
 * @param retryScheduler retry policy of every instance
 */
record EngineInfrastructure(
    String jdbcUrl,
    String username,
    String password,
    String signingKey,
    String keyVersion,
    DnsResolver dnsResolver,
    SsrfAddressPolicy addressPolicy,
    SslBundles sslBundles,
    String sslBundle,
    RetryScheduler retryScheduler) {

  @Override
  public String toString() {
    return "EngineInfrastructure[jdbcUrl=" + jdbcUrl + ", keyVersion=" + keyVersion + "]";
  }
}
