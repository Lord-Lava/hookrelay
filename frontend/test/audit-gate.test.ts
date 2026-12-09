import assert from 'node:assert/strict';
import { spawnSync } from 'node:child_process';
import { mkdtempSync, rmSync, writeFileSync } from 'node:fs';
import { tmpdir } from 'node:os';
import path from 'node:path';
import { fileURLToPath } from 'node:url';
import { after, describe, test } from 'node:test';

// scripts/audit-gate.mjs run as CI runs it, against saved npm audit reports (no network).
const gate = fileURLToPath(new URL('../scripts/audit-gate.mjs', import.meta.url));
const workDirectory = mkdtempSync(path.join(tmpdir(), 'audit-gate-'));
after(() => rmSync(workDirectory, { recursive: true, force: true }));

const TODAY = '2026-12-07';
const ADVISORY = 'GHSA-2464-fhr4-w9xw';
const LOCK = { lockfileVersion: 3, packages: { '': {}, 'node_modules/next': { version: '16.5.0' } } };

type Advisory = { severity: string; url?: string };

function report(advisories: readonly Advisory[]): object {
  return {
    auditReportVersion: 2,
    vulnerabilities: advisories.length === 0 ? {} : {
      next: {
        name: 'next',
        severity: advisories[0]?.severity,
        via: advisories.map((advisory) => ({ source: 1, title: 'synthetic advisory', url: `https://github.com/advisories/${ADVISORY}`, ...advisory })),
        nodes: ['node_modules/next'],
      },
      'eslint-config-next': { name: 'eslint-config-next', severity: 'high', via: ['next'], nodes: ['node_modules/eslint-config-next'] },
    },
    metadata: { vulnerabilities: { info: 0, low: 0, moderate: 0, high: advisories.length, critical: 0 } },
  };
}

function exception(overrides: Record<string, unknown> = {}): Record<string, unknown> {
  return {
    advisory: ADVISORY,
    package: 'next',
    version: '16.5.0',
    reason: 'Image optimisation is disabled (images.unoptimized), so the vulnerable route is not reachable.',
    compensatingControls: 'No image optimizer in the standalone output; Caddy serves no /_next/image path.',
    owner: 'HookRelay maintainer',
    reviewBy: '2026-12-21',
    expires: '2027-01-05',
    ...overrides,
  };
}

let fixture = 0;
function runGate(auditReport: unknown, exceptions: unknown): { status: number | null; output: string } {
  fixture += 1;
  const reportFile = path.join(workDirectory, `report-${fixture}.json`);
  const exceptionsFile = path.join(workDirectory, `exceptions-${fixture}.json`);
  const lockFile = path.join(workDirectory, `lock-${fixture}.json`);
  writeFileSync(reportFile, typeof auditReport === 'string' ? auditReport : JSON.stringify(auditReport));
  writeFileSync(exceptionsFile, JSON.stringify(exceptions));
  writeFileSync(lockFile, JSON.stringify(LOCK));
  const result = spawnSync(process.execPath, [gate, '--audit-report', reportFile, '--exceptions', exceptionsFile,
    '--lock', lockFile, '--today', TODAY], { encoding: 'utf8' });
  return { status: result.status, output: `${result.stdout}${result.stderr}` };
}

// ==================== GATE DECISION TESTS ====================

describe('audit gate decisions', () => {
  test('givenNoAdvisory_whenGated_thenPasses', () => {
    // Given / When
    const result = runGate(report([]), []);

    // Then
    assert.equal(result.status, 0, result.output);
  });

  const blocking: ReadonlyArray<readonly [name: string, severity: string]> = [
    ['givenUnexceptedHighAdvisory_whenGated_thenFails', 'high'],
    ['givenUnexceptedCriticalAdvisory_whenGated_thenFails', 'critical'],
  ];
  for (const [name, severity] of blocking) {
    test(name, () => {
      // Given / When
      const result = runGate(report([{ severity }]), []);

      // Then
      assert.equal(result.status, 1, result.output);
      assert.match(result.output, new RegExp(`FAIL: ${ADVISORY} ${severity} next@16\\.5\\.0`));
    });
  }

  test('givenModerateAdvisory_whenGated_thenPasses', () => {
    // Given / When
    const result = runGate(report([{ severity: 'moderate' }]), []);

    // Then
    assert.equal(result.status, 0, result.output);
  });

  test('givenValidExceptionForHighAdvisory_whenGated_thenPasses', () => {
    // Given / When
    const result = runGate(report([{ severity: 'high' }]), [exception()]);

    // Then
    assert.equal(result.status, 0, result.output);
    assert.match(result.output, /excepted: GHSA-2464-fhr4-w9xw high next@16\.5\.0/);
  });

  const notCovering: ReadonlyArray<readonly [name: string, overrides: Record<string, unknown>]> = [
    ['givenExceptionForOtherVersion_whenGated_thenFails', { version: '16.4.6' }],
    ['givenExceptionForOtherPackage_whenGated_thenFails', { package: 'react' }],
    ['givenExceptionForOtherAdvisory_whenGated_thenFails', { advisory: 'GHSA-p3m5-59mp-jv5r' }],
  ];
  for (const [name, overrides] of notCovering) {
    test(name, () => {
      // Given / When
      const result = runGate(report([{ severity: 'high' }]), [exception(overrides)]);

      // Then
      assert.equal(result.status, 1, result.output);
    });
  }
});

// ==================== EXCEPTION VALIDATION TESTS ====================

describe('audit exception validation', () => {
  const invalid: ReadonlyArray<readonly [name: string, entry: Record<string, unknown>, problem: RegExp]> = [
    ['givenExpiredException_whenGated_thenFails', exception({ reviewBy: '2026-11-01', expires: '2026-12-06' }), /expired on 2026-12-06/],
    ['givenExceptionBeyondNinetyDays_whenGated_thenFails', exception({ expires: '2027-03-08' }), /more than 90 days ahead/],
    ['givenExceptionMissingOwner_whenGated_thenFails', exception({ owner: '' }), /missing or empty owner/],
    ['givenExceptionWithUnknownField_whenGated_thenFails', exception({ approvedBy: 'someone' }), /unknown field approvedBy/],
    ['givenExceptionWithRangeVersion_whenGated_thenFails', exception({ version: '^16.5.0' }), /is not exact/],
    ['givenExceptionReviewedAfterExpiry_whenGated_thenFails', exception({ reviewBy: '2027-01-06' }), /reviewBy is after expires/],
  ];
  for (const [name, entry, problem] of invalid) {
    test(name, () => {
      // Given / When
      const result = runGate(report([{ severity: 'high' }]), [entry]);

      // Then
      assert.equal(result.status, 1, result.output);
      assert.match(result.output, problem);
    });
  }

  test('givenExceptionsNotAnArray_whenGated_thenFails', () => {
    // Given / When
    const result = runGate(report([]), { advisory: ADVISORY });

    // Then
    assert.equal(result.status, 1, result.output);
    assert.match(result.output, /must be a JSON array/);
  });
});

// ==================== FAIL-CLOSED TESTS ====================

describe('audit reports that are not results', () => {
  const unusable: ReadonlyArray<readonly [name: string, auditReport: unknown]> = [
    ['givenRegistryErrorReport_whenGated_thenNotVerified', { error: { code: 'ENOTFOUND', summary: 'request to registry failed' } }],
    ['givenTruncatedReport_whenGated_thenNotVerified', '{"auditReportVersion": 2, "vulner'],
    ['givenUnknownReportVersion_whenGated_thenNotVerified', { auditReportVersion: 1, advisories: {} }],
  ];
  for (const [name, auditReport] of unusable) {
    test(name, () => {
      // Given / When
      const result = runGate(auditReport, []);

      // Then
      assert.equal(result.status, 2, result.output);
      assert.match(result.output, /NOT VERIFIED/);
    });
  }
});
