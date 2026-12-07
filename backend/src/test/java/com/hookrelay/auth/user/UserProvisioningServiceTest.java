package com.hookrelay.auth.user;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.hookrelay.auth.console.ConsolePrincipal;
import com.hookrelay.auth.console.ConsoleRateLimitedException;
import com.hookrelay.auth.user.UserRepository.StoredUser;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Consumer;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InOrder;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

/**
 * Pure unit tests for {@link UserProvisioningService}'s request charge (PR #48 review, comment 10):
 * the console's request window is charged exactly once per resolution, before an equal-{@code iat}
 * conflict asks the identity provider for live claims, so a used window stops the lookup; an
 * inactive user is refused before any charge. Tests follow BDD naming convention:
 * givenX_whenY_thenZ.
 */
@ExtendWith(MockitoExtension.class)
class UserProvisioningServiceTest {

  private static final UUID USER = UUID.fromString("6a7b8c9d-0e1f-4a2b-8c3d-4e5f6a7b8c9d");
  private static final String SUBJECT = "0f1e2d3c-4b5a-4968-8776-655443322110";
  private static final String ACCESS_TOKEN = "header.payload.signature";
  private static final Instant IAT = Instant.parse("2026-12-07T10:00:00Z");

  @Mock private UserRepository users;
  @Mock private AuthoritativeUserClaimsLookup authoritativeClaims;
  @Mock private Consumer<UUID> chargeRequest;
  @InjectMocks private UserProvisioningService service;

  private ConsolePrincipal conflicting;

  @BeforeEach
  void setUp() {
    conflicting = new ConsolePrincipal(SUBJECT, IAT, "b@example.com", true, "B");
  }

  // ==================== CHARGE ORDER ====================

  @Test
  void givenEqualIatConflict_whenResolved_thenChargedOnceBeforeTheLiveLookup() {
    // Given: claims A stored at the token's iat, and a token with claims B
    stored(UserStatus.ACTIVE, true);
    AuthoritativeClaims live = new AuthoritativeClaims("b@example.com", true, "B");
    when(authoritativeClaims.lookup(conflicting, ACCESS_TOKEN)).thenReturn(Optional.of(live));
    when(users.upsertFromToken(any(), eq(SUBJECT), eq(live), eq(IAT), eq(true)))
        .thenReturn(Optional.of(user(UserStatus.ACTIVE, "b@example.com")));

    // When
    User resolved = service.resolve(conflicting, ACCESS_TOKEN, chargeRequest);

    // Then: the charge, then the lookup, then the upsert; one charge only
    assertThat(resolved.email()).isEqualTo("b@example.com");
    InOrder order = inOrder(chargeRequest, authoritativeClaims, users);
    order.verify(chargeRequest).accept(USER);
    order.verify(authoritativeClaims).lookup(conflicting, ACCESS_TOKEN);
    order.verify(users).upsertFromToken(any(), eq(SUBJECT), eq(live), eq(IAT), eq(true));
    verify(chargeRequest).accept(any());
  }

  @Test
  void givenEqualIatConflictAndWindowUsed_whenResolved_thenRateLimitedWithoutLookupOrWrite() {
    // Given
    stored(UserStatus.ACTIVE, true);
    doThrow(new ConsoleRateLimitedException(30)).when(chargeRequest).accept(USER);

    // When / Then: the identity provider is not asked and the row is not written
    assertThatThrownBy(() -> service.resolve(conflicting, ACCESS_TOKEN, chargeRequest))
        .isInstanceOf(ConsoleRateLimitedException.class);
    verifyNoInteractions(authoritativeClaims);
    verify(users, never()).upsertFromToken(any(), anyString(), any(), any(), anyBoolean());
  }

  @Test
  void givenNewSubject_whenResolved_thenChargedWithTheProvisionedUserAfterTheUpsert() {
    // Given: no row yet
    when(users.findBySubject(SUBJECT)).thenReturn(Optional.empty());
    when(users.upsertFromToken(any(), eq(SUBJECT), any(), eq(IAT), eq(false)))
        .thenReturn(Optional.of(user(UserStatus.ACTIVE, "b@example.com")));

    // When
    service.resolve(conflicting, ACCESS_TOKEN, chargeRequest);

    // Then
    InOrder order = inOrder(users, chargeRequest);
    order.verify(users).upsertFromToken(any(), eq(SUBJECT), any(), eq(IAT), eq(false));
    order.verify(chargeRequest).accept(USER);
    verifyNoInteractions(authoritativeClaims);
  }

  @Test
  void givenUnchangedRecentlySeenUser_whenResolved_thenChargedOnceWithoutWrite() {
    // Given: the stored claims are the token's, seen within the minute
    ConsolePrincipal same = new ConsolePrincipal(SUBJECT, IAT, "a@example.com", true, "A");
    stored(UserStatus.ACTIVE, true);

    // When
    User resolved = service.resolve(same, ACCESS_TOKEN, chargeRequest);

    // Then
    assertThat(resolved.id()).isEqualTo(USER);
    verify(chargeRequest).accept(USER);
    verify(users, never()).upsertFromToken(any(), anyString(), any(), any(), anyBoolean());
  }

  @Test
  void givenInactiveUser_whenResolved_thenRefusedBeforeAnyCharge() {
    // Given
    stored(UserStatus.DELETION_PENDING, true);

    // When / Then
    assertThatThrownBy(() -> service.resolve(conflicting, ACCESS_TOKEN, chargeRequest))
        .isInstanceOf(ConsoleUserInactiveException.class);
    verifyNoInteractions(chargeRequest, authoritativeClaims);
  }

  // ==================== HELPERS ====================

  /** The subject's row with claims A, verified, at the watermark {@code IAT}. */
  private void stored(UserStatus status, boolean seenRecently) {
    when(users.findBySubject(SUBJECT))
        .thenReturn(Optional.of(new StoredUser(user(status, "a@example.com"), seenRecently)));
  }

  private static User user(UserStatus status, String email) {
    return new User(USER, SUBJECT, email, true, "A", status, IAT, false, false, IAT);
  }
}
