package com.hookrelay.notification.application;

import com.hookrelay.notification.application.NotificationEmailProperties.Budget;
import com.hookrelay.notification.application.NotificationEmailProperties.Provider;
import com.hookrelay.notification.application.NotificationEmailProperties.Worker;
import com.hookrelay.notification.infrastructure.resend.ResendProperties;
import java.time.Duration;

/** Settings of the email tests: enabled, resend, a synthetic key and the defaults otherwise. */
public final class EmailTestProperties {

  /** A synthetic Resend API key; it protects nothing. */
  public static final String SYNTHETIC_API_KEY = "re_synthetic_email_test_key_not_a_secret";

  private EmailTestProperties() {}

  /** Enabled with the defaults, on {@code baseUrl}, without pacing or scheduling. */
  public static NotificationEmailProperties enabled(String baseUrl, String instanceId) {
    return enabled(baseUrl, worker(instanceId, 3), new Budget(0, 0));
  }

  /** Enabled with {@code worker} and {@code budget}. */
  public static NotificationEmailProperties enabled(String baseUrl, Worker worker, Budget budget) {
    return new NotificationEmailProperties(
        true,
        Provider.RESEND,
        "notifications@notify.example.com",
        null,
        "support@example.com",
        null,
        "test",
        worker,
        null,
        null,
        budget,
        null,
        null,
        null,
        new ResendProperties(baseUrl, SYNTHETIC_API_KEY, null, null, null, null, null));
  }

  /** A worker of {@code instanceId} claiming {@code batchSize} rows, not scheduled, unpaced. */
  public static Worker worker(String instanceId, int batchSize) {
    return new Worker(instanceId, null, batchSize, null, null, null, Duration.ZERO, false);
  }
}
