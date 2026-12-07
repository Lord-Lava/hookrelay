package com.hookrelay.auth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.UUID;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.mockito.junit.jupiter.MockitoExtension;

/**
 * Pure unit tests for {@link Actor} and {@link ProjectIdentity} ({@code docs/AUTH_PLAN.md} step
 * A.5, H.5): the sealed hierarchy is matched exhaustively (the {@code switch} below has no default
 * and compiles only while {@link ApiKeyActor} and {@link UserActor} are the only kinds), each actor
 * carries its ID, and an identity always names its tenant and actor. Tests follow BDD naming
 * convention: givenX_whenY_thenZ.
 */
@ExtendWith(MockitoExtension.class)
class ActorTest {

  private static final UUID ID = UUID.fromString("7d6b3f8e-2a51-4c1d-9e0f-0a1b2c3d4e5f");

  /** The audit column an actor is recorded in, by an exhaustive switch without a default. */
  private static String column(Actor actor) {
    return switch (actor) {
      case ApiKeyActor key -> "actor_api_key_id=" + key.apiKeyId();
      case UserActor user -> "actor_user_id=" + user.userId();
    };
  }

  static Stream<Arguments> actors() {
    return Stream.of(
        Arguments.of(new ApiKeyActor(ID), "actor_api_key_id=" + ID),
        Arguments.of(new UserActor(ID), "actor_user_id=" + ID));
  }

  // ==================== PATTERN MATCHING TESTS ====================

  @ParameterizedTest
  @MethodSource("actors")
  void givenEachKindOfActor_whenMatchedExhaustively_thenItsOwnColumnAndId(
      Actor actor, String expected) {
    // Given: one actor of each kind

    // When
    String recorded = column(actor);

    // Then
    assertThat(recorded).isEqualTo(expected);
  }

  @Test
  void givenSameId_whenApiKeyAndUserActorsCompared_thenNotEqual() {
    // Given
    Actor key = new ApiKeyActor(ID);
    Actor user = new UserActor(ID);

    // When / Then: the kind is part of the identity, not only the ID
    assertThat(key).isNotEqualTo(user);
    assertThat(key).isEqualTo(new ApiKeyActor(ID));
  }

  // ==================== VALIDATION TESTS ====================

  @Test
  void givenNullIds_whenActorsCreated_thenNullPointerException() {
    // When / Then
    assertThatThrownBy(() -> new ApiKeyActor(null)).isInstanceOf(NullPointerException.class);
    assertThatThrownBy(() -> new UserActor(null)).isInstanceOf(NullPointerException.class);
  }

  @Test
  void givenMissingTenantOrActor_whenProjectIdentityCreated_thenNullPointerException() {
    // Given
    UUID organization = UUID.randomUUID();
    UUID project = UUID.randomUUID();
    Actor actor = new UserActor(ID);

    // When / Then: an identity without its tenant or its actor cannot exist
    assertThatThrownBy(() -> new ProjectIdentity(organization, project, null))
        .isInstanceOf(NullPointerException.class)
        .hasMessage("actor");
    assertThatThrownBy(() -> new ProjectIdentity(null, project, actor))
        .isInstanceOf(NullPointerException.class);
    assertThatThrownBy(() -> new ProjectIdentity(organization, null, actor))
        .isInstanceOf(NullPointerException.class);
    assertThat(new ProjectIdentity(organization, project, actor).actor()).isEqualTo(actor);
  }
}
