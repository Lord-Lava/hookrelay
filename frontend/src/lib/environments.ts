/**
 * The environments of a project (docs/openapi.yaml `Environment`; docs/AUTH_PLAN.md A.5). A
 * project's environment is chosen once, at creation, and never changes. Pure and safe for client
 * components: the project form lists these options.
 */

export const ENVIRONMENTS = ['development', 'staging', 'production'] as const;

export type Environment = (typeof ENVIRONMENTS)[number];

export const ENVIRONMENT_LABELS: Readonly<Record<Environment, string>> = {
  development: 'Development',
  staging: 'Staging',
  production: 'Production',
};
