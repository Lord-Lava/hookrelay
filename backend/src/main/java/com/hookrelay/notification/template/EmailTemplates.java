package com.hookrelay.notification.template;

import java.util.EnumMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The template renderer ({@code docs/EMAIL_PLAN.md} Section 8.3, decision D-E16): JDK only, text
 * blocks with {@code ${name}} placeholders and a strict substitution. A placeholder without a
 * parameter, or a parameter no part uses, fails the render, so a template and its caller cannot
 * drift apart silently. Every value is typed ({@link EmailParameter}): sanitized to one line in the
 * subject and the text, escaped (and user text isolated) in HTML. The HTML part is a fixed layout
 * with inline CSS only: no remote image, font, style or script, no tracking pixel, no unsubscribe
 * link.
 */
public final class EmailTemplates {

  /** Longest subject, in code points. */
  public static final int SUBJECT_LENGTH = 120;

  /** The parameter every template may use for the brand. */
  public static final String PRODUCT = "product";

  private static final Pattern PLACEHOLDER = Pattern.compile("\\$\\{([a-zA-Z][a-zA-Z0-9]*)}");

  private static final Map<TemplateId, Template> TEMPLATES = templates();

  private EmailTemplates() {}

  /**
   * Renders {@code id} with {@code parameters} and the footer.
   *
   * @throws IllegalStateException when a placeholder has no parameter or a parameter is unused
   */
  public static Rendered render(
      TemplateId id, Map<String, EmailParameter> parameters, Footer footer) {
    Objects.requireNonNull(id, "id");
    Objects.requireNonNull(footer, "footer");
    Template template = TEMPLATES.get(id);
    Map<String, EmailParameter> values = new LinkedHashMap<>(parameters);
    values.put(PRODUCT, EmailParameter.fixed(footer.product()));
    Set<String> used = new HashSet<>();
    String subject =
        SingleLine.sanitize(
            substitute(template.subject(), values, used, EmailParameter::subject), SUBJECT_LENGTH);
    String text = substitute(template.text(), values, used, EmailParameter::text);
    String html = substitute(template.html(), values, used, EmailParameter::html);
    Set<String> unused = new HashSet<>(values.keySet());
    unused.removeAll(used);
    unused.remove(PRODUCT);
    if (!unused.isEmpty()) {
      throw new IllegalStateException("Template " + id + " does not use " + unused);
    }
    return new Rendered(
        subject, text.stripTrailing() + "\n\n-- \n" + footer.text() + "\n", layout(html, footer));
  }

  /** Whether {@code id} has a template (every {@link TemplateId} has one). */
  static boolean defined(TemplateId id) {
    return TEMPLATES.containsKey(id);
  }

  private static String substitute(
      String part,
      Map<String, EmailParameter> values,
      Set<String> used,
      Function<EmailParameter, String> form) {
    Matcher matcher = PLACEHOLDER.matcher(part);
    StringBuilder out = new StringBuilder(part.length() + 64);
    while (matcher.find()) {
      String name = matcher.group(1);
      EmailParameter value = values.get(name);
      if (value == null) {
        throw new IllegalStateException("No parameter for the placeholder " + name);
      }
      used.add(name);
      matcher.appendReplacement(out, Matcher.quoteReplacement(form.apply(value)));
    }
    matcher.appendTail(out);
    return out.toString();
  }

  private static String layout(String body, Footer footer) {
    return """
    <!DOCTYPE html>
    <html lang="en">
    <head><meta charset="utf-8"><meta name="viewport" content="width=device-width">\
    <title>%s</title></head>
    <body style="margin:0;padding:0;background:#f6f7f9;">
    <table role="presentation" width="100%%" cellpadding="0" cellspacing="0" \
    style="background:#f6f7f9;"><tr><td align="center" style="padding:24px 12px;">
    <table role="presentation" width="100%%" cellpadding="0" cellspacing="0" \
    style="max-width:560px;background:#ffffff;border:1px solid #e3e5e8;border-radius:8px;">
    <tr><td style="padding:24px 28px;font-family:Arial,Helvetica,sans-serif;font-size:15px;\
    line-height:1.5;color:#1f2328;">
    <p style="margin:0 0 16px;font-weight:bold;font-size:17px;">%s</p>
    %s</td></tr>
    <tr><td style="padding:16px 28px;border-top:1px solid #e3e5e8;\
    font-family:Arial,Helvetica,sans-serif;font-size:12px;line-height:1.5;color:#59636e;">
    %s</td></tr>
    </table></td></tr></table>
    </body>
    </html>
    """
        .formatted(
            Html.escape(footer.product()), Html.escape(footer.product()), body, footer.html());
  }

  private static Map<TemplateId, Template> templates() {
    Map<TemplateId, Template> templates = new EnumMap<>(TemplateId.class);
    templates.put(TemplateId.INVITATION, InvitationTemplates.INVITATION);
    templates.put(TemplateId.INVITATION_REMINDER, InvitationTemplates.REMINDER);
    templates.put(TemplateId.MEMBER_JOINED, SecurityTemplates.MEMBER_JOINED);
    templates.put(TemplateId.MEMBER_ROLE_CHANGED, SecurityTemplates.MEMBER_ROLE_CHANGED);
    templates.put(TemplateId.MEMBER_REMOVED, SecurityTemplates.MEMBER_REMOVED);
    templates.put(TemplateId.MEMBER_REMOVED_SELF, SecurityTemplates.MEMBER_REMOVED_SELF);
    templates.put(TemplateId.MEMBER_LEFT, SecurityTemplates.MEMBER_LEFT);
    templates.put(TemplateId.ORGANIZATION_DEACTIVATED, SecurityTemplates.ORGANIZATION_DEACTIVATED);
    templates.put(TemplateId.API_KEY_CREATED, SecurityTemplates.API_KEY_CREATED);
    templates.put(TemplateId.API_KEY_REVOKED, SecurityTemplates.API_KEY_REVOKED);
    templates.put(
        TemplateId.ENDPOINT_SIGNING_SECRET_ROTATED,
        SecurityTemplates.ENDPOINT_SIGNING_SECRET_ROTATED);
    templates.put(
        TemplateId.ACCOUNT_DELETION_REQUESTED, SecurityTemplates.ACCOUNT_DELETION_REQUESTED);
    for (TemplateId id : TemplateId.values()) {
      if (!templates.containsKey(id)) {
        throw new IllegalStateException("No template for " + id);
      }
    }
    return Map.copyOf(templates);
  }

  /**
   * The rendered parts.
   *
   * @param subject the subject, one line, at most {@value #SUBJECT_LENGTH} code points
   * @param text the plain-text part with the footer
   * @param html the HTML document
   */
  public record Rendered(String subject, String text, String html) {

    @Override
    public String toString() {
      return "Rendered[redacted]";
    }
  }

  /**
   * The footer of every mail ({@code docs/EMAIL_PLAN.md} Section 8.3, review L8).
   *
   * @param product the product name, the only brand string
   * @param repliesRead whether a monitored reply-to mailbox is configured; otherwise the footer
   *     says that replies are not read
   * @param environment the deployment's name, shown in the footer of a non-production mail; null in
   *     production
   */
  public record Footer(String product, boolean repliesRead, String environment) {

    public Footer {
      Objects.requireNonNull(product, "product");
    }

    String text() {
      StringBuilder footer =
          new StringBuilder("This is a service email about your ")
              .append(product)
              .append(" account; it cannot be unsubscribed from.\n")
              .append(repliesRead ? "To reach support, reply to this email." : REPLIES_NOT_READ);
      if (environment != null) {
        footer.append("\nSent by the ").append(environment).append(" environment.");
      }
      return footer.toString();
    }

    String html() {
      return Html.escape(text()).replace("\n", "<br>\n");
    }
  }

  /** The footer sentence when no reply-to mailbox is configured. */
  public static final String REPLIES_NOT_READ = "Replies to this address are not read.";
}
