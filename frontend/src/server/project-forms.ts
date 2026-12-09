import 'server-only';

import { z } from 'zod';

import { ENVIRONMENTS } from '#lib/environments.ts';
import type { Environment } from '#lib/environments.ts';
import type { Parsed } from '#server/forms.ts';

/**
 * zod validation of the project and API-key forms (docs/FRONTEND_PLAN.md F.5 H): a project name of
 * 1 to 120 characters, an environment the owner chose (the form preselects none) and a key name of
 * 1 to 80 characters. Lengths count Unicode code points after trimming, as the backend does
 * (`codePointCount`), so the page refuses what the backend would refuse and nothing it accepts.
 * Pure, so it is unit-tested; the Server Actions only read `FormData` and call these.
 */

/**
 * Characters a displayed name may not hold: control (Cc), format (Cf, except the zero-width
 * non-joiner and joiner, which some scripts need), private-use (Co) and lone surrogates (Cs). The
 * backend also refuses unassigned code points, which depend on its Unicode version; it answers 400.
 */
const DISALLOWED = /[\p{Cc}\p{Co}\p{Cs}]|(?![\u200C\u200D])\p{Cf}/u;

function nameSchema(max: number, empty: string) {
  return z
    .string()
    .trim()
    .min(1, { error: empty })
    .refine((value) => Array.from(value).length <= max, { error: `Use at most ${max} characters.` })
    .refine((value) => !DISALLOWED.test(value), { error: 'Remove line breaks and other control or formatting characters from the name.' });
}

const projectNameSchema = nameSchema(120, 'Enter a project name.');
const apiKeyNameSchema = nameSchema(80, 'Enter a key name.');
const environmentSchema = z.enum(ENVIRONMENTS, { error: 'Choose an environment.' });

const projectSchema = z.object({ name: projectNameSchema, environment: environmentSchema });

function field(formData: FormData, name: string): string {
  const value = formData.get(name);
  return typeof value === 'string' ? value : '';
}

/** The first message of each field, keyed by the form field's name. */
function fieldErrors(error: z.ZodError): Record<string, string> {
  const errors: Record<string, string> = {};
  for (const issue of error.issues) {
    const name = String(issue.path[0] ?? 'name');
    errors[name] ??= issue.message;
  }
  return errors;
}

function parsed<T>(result: z.ZodSafeParseResult<T>, values: Record<string, string>): Parsed<T> {
  return result.success
    ? { ok: true, value: result.data }
    : { ok: false, state: { status: 'error', fieldErrors: fieldErrors(result.error), values } };
}

/** The project creation form (design E.9): a name and the deliberately chosen environment. */
export function parseProject(formData: FormData): Parsed<{ readonly name: string; readonly environment: Environment }> {
  const values = { name: field(formData, 'name'), environment: field(formData, 'environment') };
  return parsed(projectSchema.safeParse(values), values);
}

/** The project rename form (design E.11). */
export function parseProjectName(formData: FormData): Parsed<string> {
  const values = { name: field(formData, 'name') };
  return parsed(z.object({ name: projectNameSchema }).transform((form) => form.name).safeParse(values), values);
}

/** The API key form (design E.12): the key's name, 1 to 80 characters. */
export function parseApiKeyName(formData: FormData): Parsed<string> {
  const values = { name: field(formData, 'name') };
  return parsed(z.object({ name: apiKeyNameSchema }).transform((form) => form.name).safeParse(values), values);
}
