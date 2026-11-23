package com.hookrelay.testsupport.dns;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.net.InetAddress;
import java.net.UnknownHostException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.junit.jupiter.MockitoExtension;

/** Pure unit tests for {@link StaticDnsResolver}. */
@ExtendWith(MockitoExtension.class)
class StaticDnsResolverTest {

  private final StaticDnsResolver resolver = StaticDnsResolver.loopbackReceivers();

  // ==================== RESOLUTION TESTS ====================

  @Test
  void givenMappedHost_whenResolve_thenReturnsLoopbackAndCountsLookup() throws Exception {
    // When
    InetAddress[] first = resolver.resolve(StaticDnsResolver.RECEIVER_HOST);
    InetAddress[] second = resolver.resolve("RECEIVER.test");

    // Then
    assertThat(first).containsExactly(InetAddress.ofLiteral("127.0.0.1"));
    assertThat(second).containsExactly(InetAddress.ofLiteral("127.0.0.1"));
    assertThat(resolver.resolve(StaticDnsResolver.OTHER_HOST))
        .containsExactly(InetAddress.ofLiteral("127.0.0.1"));
    assertThat(resolver.lookups(StaticDnsResolver.RECEIVER_HOST)).isEqualTo(2);
    assertThat(resolver.lookups(StaticDnsResolver.OTHER_HOST)).isEqualTo(1);
  }

  @Test
  void givenUnknownHost_whenResolve_thenThrowsUnknownHostException() {
    // When / Then
    assertThatThrownBy(() -> resolver.resolve("example.com"))
        .isInstanceOf(UnknownHostException.class)
        .hasMessageContaining("example.com");
    assertThat(resolver.lookups("example.com")).isEqualTo(1);
  }

  @Test
  void givenRecordedLookups_whenReset_thenCountsReturnToZero() throws Exception {
    // Given
    resolver.resolve(StaticDnsResolver.RECEIVER_HOST);

    // When
    resolver.resetLookups();

    // Then
    assertThat(resolver.lookups(StaticDnsResolver.RECEIVER_HOST)).isZero();
  }
}
