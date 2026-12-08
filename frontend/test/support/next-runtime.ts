import { AsyncLocalStorage } from 'node:async_hooks';

/**
 * What the Next.js server sets up before it loads `next/server` (next/dist/server/
 * node-environment-baseline.js): its request-scoped stores need a global `AsyncLocalStorage`.
 * Import this module first in a test that imports `next/server` or `src/proxy.ts`.
 */
const holder = globalThis as { AsyncLocalStorage?: typeof AsyncLocalStorage };
holder.AsyncLocalStorage ??= AsyncLocalStorage;
