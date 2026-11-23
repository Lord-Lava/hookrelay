package com.hookrelay.testsupport.tls;

import static org.assertj.core.api.Assertions.assertThat;

import java.security.KeyStore;
import java.security.PrivateKey;
import java.security.cert.CertificateParsingException;
import java.security.cert.X509Certificate;
import java.time.Duration;
import java.util.Collection;
import java.util.Collections;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.junit.jupiter.MockitoExtension;

/**
 * Unit tests for the per-run test PKI. Uses the real {@code keytool}; no network or Docker.
 *
 * <p>SAN entries are {@code [type, value]} pairs: type 2 is {@code dNSName}, type 7 {@code
 * iPAddress} (RFC 5280; {@link X509Certificate#getSubjectAlternativeNames()}).
 */
@ExtendWith(MockitoExtension.class)
class TestCertificatesTest {

  private static final int DNS_NAME = 2;
  private static final int IP_ADDRESS = 7;
  private static final String SERVER_AUTH = "1.3.6.1.5.5.7.3.1";
  private static final int DIGITAL_SIGNATURE = 0;

  // ==================== RECEIVER CERTIFICATE TESTS ====================

  @Test
  void givenPerRunCertificates_whenInspected_thenReceiverCertificateHasSanDnsAndIp()
      throws Exception {
    // Given
    KeyStore receiver = TestCertificates.receiverKeyStore();

    // When
    X509Certificate certificate =
        (X509Certificate) receiver.getCertificate(TestCertificates.RECEIVER_ALIAS);

    // Then
    assertThat(subjectAlternativeNames(certificate))
        .containsExactlyInAnyOrder(
            List.of(DNS_NAME, "receiver.test"), List.of(IP_ADDRESS, "127.0.0.1"));
    assertThat(certificate.getSubjectX500Principal().getName()).isEqualTo("CN=receiver.test");
    assertThat(certificate.getPublicKey().getAlgorithm()).isEqualTo("EC");
    assertThat(certificate.getExtendedKeyUsage()).containsExactly(SERVER_AUTH);
    assertThat(certificate.getKeyUsage()[DIGITAL_SIGNATURE]).isTrue();
    assertThat(
            Duration.between(
                certificate.getNotBefore().toInstant(), certificate.getNotAfter().toInstant()))
        .isLessThanOrEqualTo(Duration.ofDays(2));
    assertThat(
            receiver.getKey(TestCertificates.RECEIVER_ALIAS, TestCertificates.keyStorePassword()))
        .isInstanceOf(PrivateKey.class);
  }

  @Test
  void givenPerRunCertificates_whenOtherInspected_thenSanIsOtherTestOnly() throws Exception {
    // Given
    KeyStore other = TestCertificates.otherKeyStore();

    // When
    X509Certificate certificate =
        (X509Certificate) other.getCertificate(TestCertificates.OTHER_ALIAS);

    // Then
    assertThat(subjectAlternativeNames(certificate))
        .containsExactly(List.of(DNS_NAME, "other.test"));
    assertThat(certificate.getSubjectX500Principal().getName()).isEqualTo("CN=other.test");
  }

  // ==================== TRUSTSTORE TESTS ====================

  @Test
  void givenTruststore_whenLoaded_thenContainsReceiverAndOtherCertificates() throws Exception {
    // Given
    KeyStore receiver = TestCertificates.receiverKeyStore();
    KeyStore other = TestCertificates.otherKeyStore();

    // When
    KeyStore truststore = TestCertificates.truststore();

    // Then
    assertThat(Collections.list(truststore.aliases()))
        .containsExactlyInAnyOrder(TestCertificates.RECEIVER_ALIAS, TestCertificates.OTHER_ALIAS);
    assertThat(truststore.isCertificateEntry(TestCertificates.RECEIVER_ALIAS)).isTrue();
    assertThat(truststore.isCertificateEntry(TestCertificates.OTHER_ALIAS)).isTrue();
    assertThat(truststore.getCertificate(TestCertificates.RECEIVER_ALIAS))
        .isEqualTo(receiver.getCertificate(TestCertificates.RECEIVER_ALIAS));
    assertThat(truststore.getCertificate(TestCertificates.OTHER_ALIAS))
        .isEqualTo(other.getCertificate(TestCertificates.OTHER_ALIAS));
    assertThat(TestCertificates.truststorePath()).isRegularFile();
  }

  @Test
  void givenTruststore_whenClientContextBuilt_thenUsesTlsProtocol() {
    // When
    var context = TestCertificates.clientSslContext();

    // Then
    assertThat(context.getProtocol()).isEqualTo("TLS");
  }

  private static List<List<?>> subjectAlternativeNames(X509Certificate certificate)
      throws CertificateParsingException {
    Collection<List<?>> names = certificate.getSubjectAlternativeNames();
    return names == null ? List.of() : List.copyOf(names);
  }
}
