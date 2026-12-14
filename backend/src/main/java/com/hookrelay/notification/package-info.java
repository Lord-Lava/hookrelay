/**
 * Transactional email ({@code docs/EMAIL_PLAN.md}, ADR-041): the durable email outbox, the
 * provider-agnostic {@link com.hookrelay.notification.application.EmailSender} port, templates and
 * the provider adapters ({@code infrastructure.resend}, {@code infrastructure.capture}).
 *
 * <p>Dependency rule (Section 5.3, checked by {@code verifyImportHygiene}): this package may import
 * {@code com.hookrelay.common}, {@code com.hookrelay.console} and {@code com.hookrelay.security}
 * from the project and nothing else. Feature packages depend on it, never the reverse.
 */
package com.hookrelay.notification;
