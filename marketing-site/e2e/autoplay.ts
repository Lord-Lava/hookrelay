// What the hero's autoplay gate measures of the machine (src/scripts/hero-lifecycle.ts, motionWelcome
// and smoothFrames), fixed so that a slow runner does not close it: the core count and the rate of the
// first 30 animation frames. A slow runner draws WebKit's first frames more than 50 ms apart, and the
// hero then rightly does not autoplay. Drawing those frames and the rewind still takes the runner's own
// time (over 5 s on a starved one), which the tests' wait for "playing" must allow.
import type { Page } from '@playwright/test';

/** 60 frames a second. */
const SMOOTH_FRAME_MS = 1000 / 60;

/**
 * Before the page's scripts: reports eight processor cores, and gives animation-frame callbacks a
 * clock that advances by `frameMs` with each frame, however long the frame took. The frames themselves,
 * timers and Web Animations keep real time.
 */
export async function fixAutoplayGate(page: Page, frameMs = SMOOTH_FRAME_MS): Promise<void> {
  await page.addInitScript((step) => {
    Object.defineProperty(navigator, 'hardwareConcurrency', { configurable: true, get: () => 8 });
    const request = window.requestAnimationFrame.bind(window);
    let real: number | undefined;
    let fixed = 0;
    window.requestAnimationFrame = (callback) => request((time) => {
      // Callbacks of one frame get the same time.
      if (time !== real) {
        real = time;
        fixed += step;
      }
      callback(fixed);
    });
  }, frameMs);
}
