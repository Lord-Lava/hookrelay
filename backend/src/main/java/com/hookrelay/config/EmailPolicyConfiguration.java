package com.hookrelay.config;

import com.hookrelay.notification.application.EmailNotificationService;
import com.hookrelay.notification.application.EmailSendPolicy;
import com.hookrelay.organization.application.OrganizationEmailSendPolicy;
import com.hookrelay.organization.repository.EmailEligibilityRepository;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBooleanProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * The send-time check of transactional email ({@code docs/EMAIL_PLAN.md} Section 8.2, decision
 * D-E64): the organization module's {@link EmailSendPolicy}, present whenever email is enabled,
 * also with the console disabled (machine-API secret rotations queue security mail then). {@link
 * NotificationConfiguration} refuses to start the dispatch loop without it.
 */
@Configuration(proxyBeanMethods = false)
@ConditionalOnBooleanProperty("hookrelay.notification.email.enabled")
public class EmailPolicyConfiguration {

  @Bean
  EmailSendPolicy organizationEmailSendPolicy(JdbcTemplate jdbc, EmailNotificationService emails) {
    return new OrganizationEmailSendPolicy(new EmailEligibilityRepository(jdbc), emails);
  }
}
