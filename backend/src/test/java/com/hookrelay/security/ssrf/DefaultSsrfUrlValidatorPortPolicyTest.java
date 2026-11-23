package com.hookrelay.security.ssrf;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.net.InetAddress;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

/**
 * Pure unit tests proving that {@link DefaultSsrfUrlValidator} takes its port rule from the
 * injected {@link SsrfAddressPolicy} (ruling X-01).
 *
 * <p>Together with {@code PublicInternetAddressPolicyTest} they show that a URL accepted in
 * production never carries an explicit port other than 443: the production policy rejects it, a
 * policy permitting the port makes the same URL pass (so the validator has no hard-coded port), and
 * a URL without a port never consults the rule (the transport then connects to 443). The URLs use a
 * public IP literal, so no DNS lookup is involved.
 */
@ExtendWith(MockitoExtension.class)
class DefaultSsrfUrlValidatorPortPolicyTest {

  private static final String URL_WITH_PORT_8443 = "https://93.184.216.34:8443/webhook";
  private static final String URL_WITHOUT_PORT = "https://93.184.216.34/webhook";
  private static final InetAddress PUBLIC_ADDRESS = InetAddress.ofLiteral("93.184.216.34");

  private final PublicInternetAddressPolicy productionPolicy = new PublicInternetAddressPolicy();

  @Mock private DnsResolver resolver;
  @Mock private SsrfAddressPolicy stubPolicy;

  // ==================== PRODUCTION POLICY TESTS ====================

  @Test
  void
      givenProductionPolicy_whenValidateUrlWithExplicitPort8443_thenRejectedWithOnlyPort443Message() {
    // Given
    DefaultSsrfUrlValidator validator = new DefaultSsrfUrlValidator(resolver, productionPolicy);

    // When / Then
    assertThatThrownBy(() -> validator.validate(URL_WITH_PORT_8443))
        .isInstanceOf(SsrfValidationException.class)
        .hasMessage("Only port 443 is allowed");
    verifyNoInteractions(resolver);
  }

  // ==================== POLICY DELEGATION TESTS ====================

  @Test
  void givenPolicyPermittingPort8443_whenValidateSameUrl_thenAccepted() {
    // Given
    when(stubPolicy.isPortAllowed(anyInt())).thenAnswer(call -> (int) call.getArgument(0) == 8443);
    delegateAddressRuleToProductionPolicy();
    DefaultSsrfUrlValidator validator = new DefaultSsrfUrlValidator(resolver, stubPolicy);

    // When / Then
    assertThatCode(() -> validator.validate(URL_WITH_PORT_8443)).doesNotThrowAnyException();
    verify(stubPolicy).isPortAllowed(8443);
    verify(stubPolicy).validate(PUBLIC_ADDRESS);
    verifyNoInteractions(resolver);
  }

  @Test
  void givenUrlWithoutPort_whenValidate_thenIsPortAllowedNotConsulted() {
    // Given
    delegateAddressRuleToProductionPolicy();
    DefaultSsrfUrlValidator validator = new DefaultSsrfUrlValidator(resolver, stubPolicy);

    // When
    validator.validate(URL_WITHOUT_PORT);

    // Then
    verify(stubPolicy, never()).isPortAllowed(anyInt());
    verify(stubPolicy).validate(PUBLIC_ADDRESS);
    verifyNoInteractions(resolver);
  }

  private void delegateAddressRuleToProductionPolicy() {
    doAnswer(
            call -> {
              productionPolicy.validate(call.getArgument(0));
              return null;
            })
        .when(stubPolicy)
        .validate(any(InetAddress.class));
  }
}
