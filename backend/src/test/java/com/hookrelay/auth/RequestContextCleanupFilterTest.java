package com.hookrelay.auth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.verify;

import com.hookrelay.common.logging.LogContext;
import com.hookrelay.console.ConsoleCaller;
import com.hookrelay.console.ConsoleContext;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.ServletRequest;
import jakarta.servlet.ServletResponse;
import java.io.IOException;
import java.util.UUID;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.slf4j.MDC;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

/**
 * {@link RequestContextCleanupFilter} (decision D-A17, step A.2 of {@code docs/AUTH_PLAN.md}): the
 * console caller, the tenant and the MDC {@code userId} that the rest of the request set are gone
 * when the filter returns, whether the chain returned or threw.
 */
@ExtendWith(MockitoExtension.class)
class RequestContextCleanupFilterTest {

  private static final UUID USER_ID = UUID.fromString("0b5b7c1e-4d2a-4f6e-9c3b-1a2d3e4f5a6b");

  @Mock private FilterChain chain;

  private final RequestContextCleanupFilter filter = new RequestContextCleanupFilter();
  private final MockHttpServletRequest request =
      new MockHttpServletRequest("GET", "/v1/console/me");
  private final MockHttpServletResponse response = new MockHttpServletResponse();

  @AfterEach
  void clearThread() {
    ConsoleContext.clear();
    TenantContext.clear();
    MDC.clear();
  }

  // ==================== CLEANUP TESTS ====================

  static Stream<Exception> failures() {
    return Stream.of(
        new IllegalStateException("handler failed"),
        new ServletException("servlet failed"),
        new IOException("client went away"));
  }

  @ParameterizedTest
  @MethodSource("failures")
  void givenChainThrows_whenFiltered_thenAllContextsCleared(Exception failure) throws Exception {
    // Given: the chain sets every context, then throws
    doAnswer(
            invocation -> {
              setEveryContext();
              throw failure;
            })
        .when(chain)
        .doFilter(any(ServletRequest.class), any(ServletResponse.class));

    // When
    assertThatThrownBy(() -> filter.doFilter(request, response, chain)).isSameAs(failure);

    // Then
    assertEveryContextCleared();
  }

  @Test
  void givenChainReturns_whenFiltered_thenAllContextsCleared() throws Exception {
    // Given
    doAnswer(
            invocation -> {
              setEveryContext();
              return null;
            })
        .when(chain)
        .doFilter(any(ServletRequest.class), any(ServletResponse.class));

    // When
    filter.doFilter(request, response, chain);

    // Then
    assertEveryContextCleared();
    verify(chain).doFilter(request, response);
  }

  @Test
  void givenRequestIdInMdc_whenChainThrows_thenOnlyUserIdRemoved() throws Exception {
    // Given: the request id is RequestIdFilter's; only the user id is this filter's to remove
    MDC.put(LogContext.REQUEST_ID, "req-1");
    doThrow(new IllegalStateException("handler failed"))
        .when(chain)
        .doFilter(any(ServletRequest.class), any(ServletResponse.class));

    // When
    assertThatThrownBy(() -> filter.doFilter(request, response, chain))
        .isInstanceOf(IllegalStateException.class);

    // Then
    assertThat(MDC.get(LogContext.REQUEST_ID)).isEqualTo("req-1");
    assertEveryContextCleared();
  }

  // ==================== HELPERS ====================

  private static void setEveryContext() {
    ConsoleContext.set(new ConsoleCaller(USER_ID, "subject", true));
    TenantContext.set(
        new ProjectIdentity(
            UUID.randomUUID(), UUID.randomUUID(), new ApiKeyActor(UUID.randomUUID())));
    MDC.put(LogContext.USER_ID, USER_ID.toString());
  }

  private static void assertEveryContextCleared() {
    assertThat(ConsoleContext.current()).isEmpty();
    assertThatThrownBy(TenantContext::require).isInstanceOf(AuthenticationRequiredException.class);
    assertThat(MDC.get(LogContext.USER_ID)).isNull();
  }
}
