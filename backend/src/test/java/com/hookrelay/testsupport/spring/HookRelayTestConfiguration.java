package com.hookrelay.testsupport.spring;

import com.hookrelay.security.ssrf.PublicInternetAddressPolicy;
import com.hookrelay.testsupport.dns.StaticDnsResolver;
import com.hookrelay.testsupport.ssrf.LoopbackReceiverAddressPolicy;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;

/**
 * Test seams for every Spring integration test context.
 *
 * <p>A {@code @TestConfiguration} is excluded from component scanning and only takes effect when
 * imported; {@link AbstractHookRelayIntegrationTest} imports it. Never turn these beans into
 * {@code @Component}s: anything under {@code com.hookrelay} in the test source set would silently
 * join every context.
 *
 * <p>Both beans are {@code @Primary} over their production counterparts ({@code SystemDnsResolver},
 * {@link PublicInternetAddressPolicy}), which remain in the context.
 */
@TestConfiguration(proxyBeanMethods = false)
public class HookRelayTestConfiguration {

  /** Resolves {@code receiver.test} and {@code other.test} to 127.0.0.1; nothing else. */
  @Bean
  @Primary
  StaticDnsResolver staticDnsResolver() {
    return StaticDnsResolver.loopbackReceivers();
  }

  /** Production policy plus 127.0.0.1 and the ports of running TLS receiver fixtures. */
  @Bean
  @Primary
  LoopbackReceiverAddressPolicy loopbackReceiverAddressPolicy(
      PublicInternetAddressPolicy productionPolicy) {
    return new LoopbackReceiverAddressPolicy(productionPolicy);
  }
}
