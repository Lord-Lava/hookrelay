/**
 * Runs once when the Next.js server starts, before it serves a request (docs/FRONTEND_PLAN.md
 * section 8): validates the configuration, which stops the process with status 1 and the names of
 * the invalid variables when it is wrong, and starts the BFF's 60-second housekeeping. `next build`
 * never calls it, so the build needs no runtime variables.
 */
export async function register(): Promise<void> {
  if (process.env['NEXT_RUNTIME'] !== 'nodejs') {
    return;
  }
  const { startBff } = await import('#server/bff.ts');
  startBff();
}
