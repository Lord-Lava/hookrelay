package com.hookrelay.notification.application;

import com.hookrelay.notification.domain.EmailEnvelope;
import com.hookrelay.notification.domain.EmailTag;
import com.hookrelay.notification.template.EmailParameter;
import com.hookrelay.notification.template.EmailTemplates;
import com.hookrelay.notification.template.EmailTemplates.Footer;
import com.hookrelay.notification.template.EmailTemplates.Rendered;
import com.hookrelay.notification.template.TemplateId;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Builds the envelope of one message ({@code docs/EMAIL_PLAN.md} Section 8.3): the template's
 * subject, text and HTML, the configured sender and reply-to, and the bounded provider tags {@code
 * kind} and {@code environment}. Pure CPU, no I/O: callers render before any SQL (decision D-E29).
 *
 * <p>While email is disabled no sender is configured; the envelope then carries {@value
 * #DISABLED_SENDER}, and {@link EmailNotificationService} stores neither it nor any content (the
 * message is recorded as cancelled), so that placeholder is never sent.
 */
public class EmailComposer {

  /** The sender of an envelope built while email is disabled; never stored or sent. */
  static final String DISABLED_SENDER = "notifications@email-disabled.invalid";

  /** Environment tags that name production: their mails carry no environment footer. */
  private static final Set<String> PRODUCTION_TAGS = Set.of("production", "prod");

  private final NotificationEmailProperties properties;

  public EmailComposer(NotificationEmailProperties properties) {
    this.properties = Objects.requireNonNull(properties, "properties");
  }

  /**
   * The envelope of template {@code id} to {@code to}.
   *
   * @throws IllegalStateException when the parameters do not match the template
   * @throws IllegalArgumentException when the rendered envelope is invalid (an address, a size)
   */
  public EmailEnvelope compose(TemplateId id, String to, Map<String, EmailParameter> parameters) {
    String environment = properties.environmentTag();
    Footer footer =
        new Footer(
            properties.productName(),
            properties.replyTo() != null,
            PRODUCTION_TAGS.contains(environment.toLowerCase(Locale.ROOT)) ? null : environment);
    Rendered rendered = EmailTemplates.render(id, parameters, footer);
    return new EmailEnvelope(
        properties.fromAddress() == null ? DISABLED_SENDER : properties.fromAddress(),
        properties.fromName(),
        properties.replyTo(),
        to,
        rendered.subject(),
        rendered.text(),
        rendered.html(),
        List.of(
            new EmailTag("kind", id.kind().tagValue()), new EmailTag("environment", environment)));
  }
}
