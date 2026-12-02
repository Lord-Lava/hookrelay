package com.hookrelay.auth;

import java.util.UUID;

/**
 * The authenticated caller of one request, derived from its API key (ADR-005): the key's project
 * and organization, and the key's own id, which audit rows record as the actor.
 */
public record ProjectIdentity(UUID organizationId, UUID projectId, UUID apiKeyId) {}
