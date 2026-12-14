package com.hookrelay.notification.template;

/**
 * The two invitation kinds ({@code docs/EMAIL_PLAN.md} Section 8.1, E3). The accept link is the
 * only secret any mail carries; the inviter's stored address is shown so the recipient can judge
 * the invitation (threat T4).
 */
final class InvitationTemplates {

  static final Template INVITATION =
      new Template(
          "${product}: You're invited to join ${organization}",
          """
          ${inviter} invited you to join ${organization} on ${product} with the ${role} role.

          Accept the invitation:
          ${acceptLink}

          The link works until ${expiresAt}, once, and only for the account whose verified email \
          is this address. If you did not expect this invitation, you can ignore this email.
          """,
          """
          <p style="margin:0 0 16px;">${inviter} invited you to join ${organization} on \
          ${product} with the ${role} role.</p>
          <p style="margin:24px 0;"><a href="${acceptLink}" style="display:inline-block;\
          padding:10px 18px;background:#4f46e5;color:#ffffff;text-decoration:none;\
          border-radius:6px;font-weight:bold;">Accept the invitation</a></p>
          <p style="margin:0 0 16px;">Or copy this link into your browser:<br>\
          <span style="word-break:break-all;">${acceptLink}</span></p>
          <p style="margin:0;">The link works until ${expiresAt}, once, and only for the account \
          whose verified email is this address. If you did not expect this invitation, you can \
          ignore this email.</p>
          """);

  static final Template REMINDER =
      new Template(
          "${product}: Reminder: your invitation to ${organization} expires on ${expiresAt}",
          """
          ${inviter} invited you to join ${organization} on ${product} with the ${role} role. The \
          invitation is still open.

          Accept the invitation:
          ${acceptLink}

          The link works until ${expiresAt}, once, and only for the account whose verified email \
          is this address. If you do not want to join, you can ignore this email.
          """,
          """
          <p style="margin:0 0 16px;">${inviter} invited you to join ${organization} on \
          ${product} with the ${role} role. The invitation is still open.</p>
          <p style="margin:24px 0;"><a href="${acceptLink}" style="display:inline-block;\
          padding:10px 18px;background:#4f46e5;color:#ffffff;text-decoration:none;\
          border-radius:6px;font-weight:bold;">Accept the invitation</a></p>
          <p style="margin:0 0 16px;">Or copy this link into your browser:<br>\
          <span style="word-break:break-all;">${acceptLink}</span></p>
          <p style="margin:0;">The link works until ${expiresAt}, once, and only for the account \
          whose verified email is this address. If you do not want to join, you can ignore this \
          email.</p>
          """);

  private InvitationTemplates() {}
}
