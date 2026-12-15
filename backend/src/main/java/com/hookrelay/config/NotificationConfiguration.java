package com.hookrelay.config;

import com.hookrelay.common.Brand;
import com.hookrelay.console.ConsoleProperties;
import com.hookrelay.delivery.application.DeliveryDispatcherProperties;
import com.hookrelay.notification.application.EmailComposer;
import com.hookrelay.notification.application.EmailDispatchJob;
import com.hookrelay.notification.application.EmailMeters;
import com.hookrelay.notification.application.EmailNotificationService;
import com.hookrelay.notification.application.EmailSendPolicy;
import com.hookrelay.notification.application.EmailSender;
import com.hookrelay.notification.application.NotificationEmailProperties;
import com.hookrelay.notification.infrastructure.capture.CaptureEmailSender;
import com.hookrelay.notification.infrastructure.resend.ResendClient;
import com.hookrelay.notification.infrastructure.resend.ResendEmailSender;
import com.hookrelay.notification.repository.EmailMessageRepository;
import com.hookrelay.outbox.OutboxProperties;
import com.hookrelay.retention.RetentionProperties;
import com.hookrelay.security.EmailContentCipher;
import com.hookrelay.security.SigningProperties;
import io.micrometer.core.instrument.MeterRegistry;
import java.nio.file.Path;
import java.time.Clock;
import java.util.random.RandomGenerator;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBooleanProperty;
import org.springframework.boot.autoconfigure.task.TaskSchedulingProperties;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.info.BuildProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;
import org.springframework.core.env.Profiles;
import org.springframework.transaction.PlatformTransactionManager;

/**
 * Transactional email wiring ({@code docs/EMAIL_PLAN.md} Sections 5, 7 and 11). Binds and validates
 * {@code hookrelay.notification.email.*} in every context, also when email is disabled, so an
 * invalid setting always fails startup. The content cipher, the lifecycle meters and {@link
 * EmailNotificationService} exist in every context (with email disabled the service records queued
 * mail as cancelled); the {@link EmailSender} and the {@link EmailDispatchJob} only when {@code
 * hookrelay.notification.email.enabled=true}.
 *
 * <p>Time comes from a {@link Clock} bean when the context has exactly one (tests move it), else
 * from the UTC system clock (decision D-E30).
 */
@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(NotificationEmailProperties.class)
public class NotificationConfiguration {

  /**
   * The User-Agent when the build version is unknown (Resend refuses requests without one): the
   * product name of the brand registry.
   */
  static final String PRODUCT_USER_AGENT = Brand.PRODUCT_NAME;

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

  /** The envelope builder of every caller that queues mail (Section 8.3). */
  @Bean
  EmailComposer emailComposer(NotificationEmailProperties properties) {
    return new EmailComposer(properties);
  }

  @Bean
  EmailMeters emailMeters(MeterRegistry registry) {
    return new EmailMeters(registry);
  }

  @Bean
  EmailNotificationService emailNotificationService(
      EmailMessageRepository repository,
      EmailContentCipher cipher,
      NotificationEmailProperties properties,
      EmailMeters meters,
      PlatformTransactionManager transactionManager,
      ObjectProvider<Clock> clock) {
    return new EmailNotificationService(
        repository, cipher, properties, meters, transactionManager, clock(clock));
  }

  /**
   * The dispatch loop. One scheduler thread per scheduled loop: start-up fails when {@code
   * spring.task.scheduling.pool.size} is below the loops this instance runs, the email loop
   * included ({@link SchedulerLoops}). Start-up also fails without the organization module's {@link
   * EmailSendPolicy} ({@link EmailPolicyConfiguration}; decision D-E64 as changed by the
   * maintainer): machine-API secret rotations queue security mail with the console disabled, and
   * only that policy re-checks a recipient's eligibility at send time.
   */
  @Bean
  @ConditionalOnBooleanProperty("hookrelay.notification.email.enabled")
  EmailDispatchJob emailDispatchJob(
      EmailMessageRepository repository,
      EmailSender sender,
      EmailContentCipher cipher,
      ObjectProvider<EmailSendPolicy> policy,
      NotificationEmailProperties properties,
      EmailMeters meters,
      MeterRegistry registry,
      ObjectProvider<Clock> clock,
      ObjectProvider<TaskSchedulingProperties> scheduling,
      ObjectProvider<OutboxProperties> outbox,
      ObjectProvider<RetentionProperties> retention,
      ObjectProvider<DeliveryDispatcherProperties> dispatcher,
      ObjectProvider<ConsoleProperties> console) {
    TaskSchedulingProperties schedulingProperties = scheduling.getIfAvailable();
    if (schedulingProperties != null) {
      OutboxProperties outboxProperties = outbox.getIfAvailable();
      RetentionProperties retentionProperties = retention.getIfAvailable();
      DeliveryDispatcherProperties dispatcherProperties = dispatcher.getIfAvailable();
      ConsoleProperties consoleProperties = console.getIfAvailable();
      SchedulerLoops.require(
          schedulingProperties.getPool().getSize(),
          retentionProperties != null && retentionProperties.enabled(),
          outboxProperties != null && outboxProperties.enabled(),
          dispatcherProperties != null && dispatcherProperties.enabled(),
          consoleProperties != null && consoleProperties.enabled(),
          true);
    }
    EmailSendPolicy sendPolicy = policy.getIfUnique();
    if (sendPolicy == null) {
      throw new IllegalStateException(
          "hookrelay.notification.email.enabled=true requires the organization module's"
              + " EmailSendPolicy (EmailPolicyConfiguration)");
    }
    return new EmailDispatchJob(
        repository,
        sender,
        cipher,
        sendPolicy,
        properties,
        meters,
        registry,
        clock(clock),
        RandomGenerator.getDefault(),
        duration -> Thread.sleep(duration),
        System::nanoTime);
  }

  private static Clock clock(ObjectProvider<Clock> clock) {
    return clock.getIfUnique(Clock::systemUTC);
  }

  /** {@code <product name>/<version>} from the build information, else the product name. */
  static String userAgent(BuildProperties build) {
    String version = build == null ? null : build.getVersion();
    return version == null || version.isBlank()
        ? PRODUCT_USER_AGENT
        : PRODUCT_USER_AGENT + "/" + version;
  }
}
