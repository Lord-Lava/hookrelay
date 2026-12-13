package com.hookrelay.notification.template;

/**
 * The nine security kinds and the removed user's variant ({@code docs/EMAIL_PLAN.md} Section 8.1,
 * E4). They name what changed, who changed it and when, link to the dashboard page where it can be
 * reviewed, and carry no secret: an API key mail shows the public prefix, a rotation mail the
 * endpoint's host only (a URL can carry secrets), and the removed user's copy omits the remover's
 * address (review L9).
 */
final class SecurityTemplates {

  private static final String BUTTON_STYLE =
      "display:inline-block;padding:10px 18px;background:#4f46e5;color:#ffffff;"
          + "text-decoration:none;border-radius:6px;font-weight:bold;";

  static final Template MEMBER_JOINED =
      new Template(
          "${product}: ${member} joined ${organization}",
          """
          ${member} joined ${organization} on ${product} with the ${role} role at ${time}.

          Review the members of the organization:
          ${link}
          """,
          html(
              """
              <p style="margin:0 0 16px;">${member} joined ${organization} on ${product} with the \
              ${role} role at ${time}.</p>
              """,
              "Review the members"));

  static final Template MEMBER_ROLE_CHANGED =
      new Template(
          "${product}: Role changed in ${organization}: ${member} is now ${role}",
          """
          ${actor} changed the role of ${member} in ${organization} on ${product} from \
          ${fromRole} to ${role} at ${time}.

          Review the members of the organization:
          ${link}

          If you did not expect this change, review the organization's members and audit log.
          """,
          html(
              """
              <p style="margin:0 0 16px;">${actor} changed the role of ${member} in \
              ${organization} on ${product} from ${fromRole} to ${role} at ${time}.</p>
              <p style="margin:0 0 16px;">If you did not expect this change, review the \
              organization's members and audit log.</p>
              """,
              "Review the members"));

  static final Template MEMBER_REMOVED =
      new Template(
          "${product}: ${member} was removed from ${organization}",
          """
          ${actor} removed ${member} (${role}) from ${organization} on ${product} at ${time}.

          Review the members of the organization:
          ${link}
          """,
          html(
              """
              <p style="margin:0 0 16px;">${actor} removed ${member} (${role}) from \
              ${organization} on ${product} at ${time}.</p>
              """,
              "Review the members"));

  /** The removed user's copy: without the remover's address (review L9). */
  static final Template MEMBER_REMOVED_SELF =
      new Template(
          "${product}: You were removed from ${organization}",
          """
          Your membership of ${organization} on ${product} (${role}) was removed at ${time}. You no \
          longer have access to the organization or its projects.

          Your organizations:
          ${link}

          If you think this is a mistake, contact an owner of the organization.
          """,
          html(
              """
              <p style="margin:0 0 16px;">Your membership of ${organization} on ${product} \
              (${role}) was removed at ${time}. You no longer have access to the organization or \
              its projects.</p>
              <p style="margin:0 0 16px;">If you think this is a mistake, contact an owner of the \
              organization.</p>
              """,
              "Your organizations"));

  static final Template MEMBER_LEFT =
      new Template(
          "${product}: ${member} left ${organization}",
          """
          ${member} left ${organization} on ${product} at ${time}. Their role was ${role}.

          Review the members of the organization:
          ${link}
          """,
          html(
              """
              <p style="margin:0 0 16px;">${member} left ${organization} on ${product} at \
              ${time}. Their role was ${role}.</p>
              """,
              "Review the members"));

  static final Template ORGANIZATION_DEACTIVATED =
      new Template(
          "${product}: ${organization} was deactivated",
          """
          ${actor} deactivated ${organization} on ${product} at ${time}.

          API keys revoked: ${apiKeys}. Open invitations revoked: ${invitations}. Deliveries of \
          events that were already accepted continue until they finish.

          Your organizations:
          ${link}
          """,
          html(
              """
              <p style="margin:0 0 16px;">${actor} deactivated ${organization} on ${product} at \
              ${time}.</p>
              <p style="margin:0 0 16px;">API keys revoked: ${apiKeys}. Open invitations revoked: \
              ${invitations}. Deliveries of events that were already accepted continue until they \
              finish.</p>
              """,
              "Your organizations"));

  static final Template API_KEY_CREATED =
      new Template(
          "${product}: New API key in ${organization} / ${project}",
          """
          ${actor} created the API key ${keyName} (prefix ${keyPrefix}) in the project ${project} \
          of ${organization} on ${product} at ${time}.

          Review the project's API keys:
          ${link}

          If you do not recognise this key, revoke it.
          """,
          html(
              """
              <p style="margin:0 0 16px;">${actor} created the API key ${keyName} (prefix \
              <code>${keyPrefix}</code>) in the project ${project} of ${organization} on \
              ${product} at ${time}.</p>
              <p style="margin:0 0 16px;">If you do not recognise this key, revoke it.</p>
              """,
              "Review the API keys"));

  static final Template API_KEY_REVOKED =
      new Template(
          "${product}: API key revoked in ${organization} / ${project}",
          """
          ${actor} revoked the API key ${keyName} (prefix ${keyPrefix}) in the project ${project} \
          of ${organization} on ${product} at ${time}. Requests with this key are refused from now \
          on.

          Review the project's API keys:
          ${link}
          """,
          html(
              """
              <p style="margin:0 0 16px;">${actor} revoked the API key ${keyName} (prefix \
              <code>${keyPrefix}</code>) in the project ${project} of ${organization} on \
              ${product} at ${time}. Requests with this key are refused from now on.</p>
              """,
              "Review the API keys"));

  static final Template ENDPOINT_SIGNING_SECRET_ROTATED =
      new Template(
          "${product}: Signing secret rotated for an endpoint in ${organization} / ${project}",
          """
          ${actor} rotated the signing secret of the endpoint ${endpointId} (${host}) in the \
          project ${project} of ${organization} on ${product} at ${time}. Its receiver must verify \
          signatures with the new secret.

          Review the endpoint:
          ${link}

          If you did not expect this rotation, review the project's API keys and the audit log.
          """,
          html(
              """
              <p style="margin:0 0 16px;">${actor} rotated the signing secret of the endpoint \
              <code>${endpointId}</code> (${host}) in the project ${project} of ${organization} \
              on ${product} at ${time}. Its receiver must verify signatures with the new \
              secret.</p>
              <p style="margin:0 0 16px;">If you did not expect this rotation, review the \
              project's API keys and the audit log.</p>
              """,
              "Review the endpoint"));

  static final Template ACCOUNT_DELETION_REQUESTED =
      new Template(
          "${product}: Your ${product} account is being deleted",
          """
          The deletion of your ${product} account was requested at ${time}. Your memberships were \
          removed and the account is being deleted. This cannot be undone.

          If you did not request this, contact support at once.
          """,
          """
          <p style="margin:0 0 16px;">The deletion of your ${product} account was requested at \
          ${time}. Your memberships were removed and the account is being deleted. This cannot be \
          undone.</p>
          <p style="margin:0;">If you did not request this, contact support at once.</p>
          """);

  private SecurityTemplates() {}

  /** {@code body} followed by the call-to-action button and the link as copyable text. */
  private static String html(String body, String action) {
    return body
        + "<p style=\"margin:24px 0;\"><a href=\"${link}\" style=\""
        + BUTTON_STYLE
        + "\">"
        + Html.escape(action)
        + "</a></p>\n"
        + "<p style=\"margin:0;\">Or copy this link into your browser:<br>"
        + "<span style=\"word-break:break-all;\">${link}</span></p>\n";
  }
}
