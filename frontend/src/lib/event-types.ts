/**
 * An event type as docs/openapi.yaml defines it for subscriptions (`eventType`: lower case, dot,
 * dash or underscore separated, at most 128 characters). It is a path segment of the subscription
 * routes, so nothing else may reach that position of a backend URL. Pure; safe for client components.
 */

export const EVENT_TYPE_PATTERN = /^[a-z0-9]+(?:[._-][a-z0-9]+)*$/;

export const EVENT_TYPE_MAX_LENGTH = 128;

export function isEventType(value: string): boolean {
  return value.length <= EVENT_TYPE_MAX_LENGTH && EVENT_TYPE_PATTERN.test(value);
}
