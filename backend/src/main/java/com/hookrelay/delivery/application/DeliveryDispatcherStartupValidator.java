package com.hookrelay.delivery.application;

import com.hookrelay.security.SigningSecretService;
import org.springframework.beans.factory.InitializingBean;

/**
 * Refuses to start the delivery dispatcher when it could never sign a webhook.
 *
 * <p>Registered by {@link DeliveryDispatcherConfiguration}, so it exists only when {@code
 * hookrelay.delivery.dispatcher.enabled=true}. Spring initialises the injected {@link
 * SigningSecretService} (including its key decoding) before this bean, so a blank {@code
 * hookrelay.signing.encryption-key} aborts context startup instead of producing a healthy process
 * whose every delivery fails (audit M-03, startup part). The message names the configuration key
 * and its environment variable only; it never contains key material.
 */
public class DeliveryDispatcherStartupValidator implements InitializingBean {

  static final String MISSING_SIGNING_KEY_MESSAGE =
      "hookrelay.delivery.dispatcher.enabled=true requires a configured"
          + " hookrelay.signing.encryption-key (SIGNING_ENCRYPTION_KEY)";

  private final SigningSecretService signingSecretService;

  public DeliveryDispatcherStartupValidator(SigningSecretService signingSecretService) {
    this.signingSecretService = signingSecretService;
  }

  @Override
  public void afterPropertiesSet() {
    if (!signingSecretService.isConfigured()) {
      throw new IllegalStateException(MISSING_SIGNING_KEY_MESSAGE);
    }
  }
}
