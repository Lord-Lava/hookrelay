// The waitlist Worker's entry point (wrangler `main`): the API on /api/* and the cron triggers. The
// static site is served by the platform's static assets; the Worker runs first on /api/* only.
import { createWorker } from './app.ts';

export default createWorker({ now: () => Date.now(), logger: (line) => console.log(line) });
