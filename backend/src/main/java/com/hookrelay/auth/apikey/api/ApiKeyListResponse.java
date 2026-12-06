package com.hookrelay.auth.apikey.api;

import com.fasterxml.jackson.annotation.JsonInclude;
import java.util.List;

/**
 * One page of a project's API keys ({@code docs/openapi.yaml} schema {@code ApiKeyList}), newest
 * first. Null values are sent as {@code null}.
 *
 * @param apiKeys the page's keys
 * @param nextCursor the opaque cursor of the next page, or null on the last page
 */
@JsonInclude(JsonInclude.Include.ALWAYS)
public record ApiKeyListResponse(List<ApiKeyResponse> apiKeys, String nextCursor) {}
