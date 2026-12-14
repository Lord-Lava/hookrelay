package com.hookrelay.notification.template;

/**
 * One template's three parts with {@code ${name}} placeholders: the subject (one line), the
 * plain-text body and the HTML body fragment that the layout wraps.
 */
record Template(String subject, String text, String html) {}
