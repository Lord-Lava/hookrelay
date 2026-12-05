package com.hookrelay.config;

import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.tomcat.TomcatConnectorCustomizer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Pins the Tomcat connector hardening on every connector of the embedded server (ruling X-08,
 * remediation step R8.1): {@code %2F} in a path is rejected with 400, a backslash is never a path
 * separator, and {@code TRACE} is answered with 405 before any application filter runs. Tomcat 11's
 * defaults are the same values today; pinning them means a changed default cannot loosen them
 * silently. {@code ProductionConfigurationGuard} rule CFG-12 refuses other values in {@code prod}.
 */
@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(TomcatHardeningProperties.class)
public class TomcatHardeningConfiguration {

  @Bean
  TomcatConnectorCustomizer tomcatHardeningConnectorCustomizer(
      TomcatHardeningProperties properties) {
    return connector -> {
      connector.setEncodedSolidusHandling(properties.encodedSolidusHandling());
      connector.setAllowBackslash(properties.allowBackslash());
      connector.setAllowTrace(properties.allowTrace());
    };
  }
}
