package com.hookrelay.endpoint.application;

import java.util.UUID;

/**
 * The {@link EndpointMutationListener} while no other implementation exists (the console is
 * disabled): it does nothing, so endpoint mutations behave exactly as they did before step A.6 of
 * {@code docs/AUTH_PLAN.md}.
 */
public final class NoOpEndpointMutationListener implements EndpointMutationListener {

  @Override
  public void beforeMutation(UUID projectId, EndpointMutation kind) {
    // Nothing to check without the console.
  }

  @Override
  public void onEndpointCreated(UUID projectId, UUID endpointId) {
    // Nothing to record without the console.
  }

  @Override
  public void onEndpointUpdated(UUID projectId, UUID endpointId) {
    // Nothing to record without the console.
  }

  @Override
  public void onEndpointEnabled(UUID projectId, UUID endpointId) {
    // Nothing to record without the console.
  }

  @Override
  public void onEndpointDisabled(UUID projectId, UUID endpointId) {
    // Nothing to record without the console.
  }

  @Override
  public void onEndpointDeleted(UUID projectId, UUID endpointId) {
    // Nothing to record without the console.
  }

  @Override
  public void onSecretRotated(UUID projectId, UUID endpointId, String endpointHost) {
    // Nothing to record without the console.
  }

  @Override
  public void onSubscriptionAdded(UUID projectId, UUID endpointId, String eventType) {
    // Nothing to record without the console.
  }

  @Override
  public void onSubscriptionRemoved(UUID projectId, UUID endpointId, String eventType) {
    // Nothing to record without the console.
  }
}
