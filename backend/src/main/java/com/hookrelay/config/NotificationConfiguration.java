package com.hookrelay.config;

import com.hookrelay.notification.application.EmailSender;
import com.hookrelay.notification.application.NotificationEmailProperties;
import com.hookrelay.notification.infrastructure.capture.CaptureEmailSender;
import com.hookrelay.notification.infrastructure.resend.ResendClient;
import com.hookrelay.notification.infrastructure.resend.ResendEmailSender;
import com.hookrelay.security.EmailContentCipher;
import com.hookrelay.security.SigningProperties;
import java.nio.file.Path;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBooleanProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.info.BuildProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;
import org.springframework.core.env.Profiles;

/**
 * Transactional email wiring ({@code docs/EMAIL_PLAN.md} Sections 5 and 11). Binds and validates
 * {@code hookrelay.notification.email.*} in every context, also when email is disabled, so an
 * invalid setting always fails startup; creates the content cipher in every context and the {@link
 * EmailSender} only when {@code hookrelay.notification.email.enabled=true}.
 */
@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(NotificationEmailProperties.class)
public class NotificationConfiguration {

  /** The User-Agent when the build version is unknown (Resend refuses requests without one). */
  static final String PRODUCT_USER_AGENT = "HookRelay";

  /**
   * The cipher of email content at rest, under the master keys of {@code hookrelay.signing.*}
   * (Section 9.1); it validates them as the signing service does.
   */
  @Bean
  EmailContentCipher emailContentCipher(SigningProperties signing) {
    return new EmailContentCipher(signing);
  }

  /**
   * The provider adapter: Resend's HTTPS API, or the capture sender of local runs and tests, which
   * refuses to start under the {@code prod} profile (CFG-19 refuses it earlier). The Resend client
   * verifies the server with the JVM's default trust store (decision D-E17) and is closed at
   * shutdown.
   */
  @Bean
  @ConditionalOnBooleanProperty("hookrelay.notification.email.enabled")
  EmailSender emailSender(
      NotificationEmailProperties properties,
      Environment environment,
      ObjectProvider<BuildProperties> build) {
    return switch (properties.provider()) {
      case RESEND ->
          new ResendEmailSender(
              new ResendClient(properties.resend(), userAgent(build.getIfAvailable())));
      case CAPTURE ->
          new CaptureEmailSender(
              Path.of(properties.capture().directory()),
              properties.capture().maxFiles(),
              environment.acceptsProfiles(
                  Profiles.of(ProductionConfigurationGuard.PRODUCTION_PROFILE)));
    };
  }

  /** {@code HookRelay/<version>} from the build information, else {@code HookRelay}. */
  static String userAgent(BuildProperties build) {
    String version = build == null ? null : build.getVersion();
    return version == null || version.isBlank()
        ? PRODUCT_USER_AGENT
        : PRODUCT_USER_AGENT + "/" + version;
  }
}
