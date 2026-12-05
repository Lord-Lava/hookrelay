package com.hookrelay.auth;

/**
 * Who acts in a request's tenant context ({@code docs/AUTH_PLAN.md} step A.5, ADR-031 amendment): a
 * machine through a project API key ({@link ApiKeyActor}, from {@link ApiKeyAuthService}) or a
 * dashboard user through a project route of the console ({@link UserActor}, from the console's
 * permission interceptor). A table that records the actor of a mutation binds exactly one of its
 * {@code actor_api_key_id} and {@code actor_user_id} columns from it, never both and never neither,
 * as its CHECK requires. The hierarchy is sealed, so a {@code switch} over it is exhaustive and a
 * new kind of actor fails compilation at every place that records one.
 */
public sealed interface Actor permits ApiKeyActor, UserActor {}
