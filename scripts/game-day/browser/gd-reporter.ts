import type { FullResult, Reporter, TestCase, TestResult } from '@playwright/test/reporter';

/**
 * The only output of a browser step (P11, item 3): the step's title and passed or failed, with the
 * fixed code of gd-steps.spec.ts's GdFail (Playwright's message `GdFail: GD-CODE <code>`), or `unexpected`.
 * It never prints an error message, a stack, a step's standard output or an attachment.
 */
const CODE = /^GdFail: GD-CODE ([a-z0-9-]{1,80})$/;
const TITLE = /^[a-z0-9-]{1,40}$/;

function write(line: string): void {
  process.stdout.write(`gd-browser: ${line}\n`);
}

export default class GdReporter implements Reporter {
  printsToStdio(): boolean {
    return true;
  }

  onStdOut(): void {}

  onStdErr(): void {}

  onError(): void {
    write('runner error');
  }

  onTestEnd(test: TestCase, result: TestResult): void {
    const title = TITLE.test(test.title) ? test.title : 'step';
    if (result.status === 'passed') {
      write(`${title} passed`);
      return;
    }
    const code = CODE.exec(result.error?.message ?? '')?.[1] ?? 'unexpected';
    write(`${title} ${result.status === 'timedOut' ? 'timed out' : 'failed'}: ${code}`);
  }

  onEnd(result: FullResult): void {
    write(`run ${result.status}`);
  }
}
