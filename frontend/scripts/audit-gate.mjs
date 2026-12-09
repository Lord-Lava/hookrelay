// npm audit gate of the dashboard (step F.1 of docs/FRONTEND_PLAN.md, H.3; AGENTS.md section 4.5).
//
// Usage (from frontend/): node scripts/audit-gate.mjs [--audit-report FILE] [--exceptions FILE]
//                                                     [--lock FILE] [--today YYYY-MM-DD]
//
// Runs `npm audit --json --audit-level=high` (or reads a saved report with --audit-report), and
// fails with exit status 1 when any HIGH or CRITICAL advisory affects an installed package version
// that no valid entry of audit-exceptions.json covers, or when an exception is malformed or expired.
// A report that npm could not produce (registry error, no network, invalid JSON) fails with exit
// status 2: an audit that did not run is "not verified", never a pass.
//
// An exception covers exactly one advisory (its GHSA ID) for one package at one exact version, and
// it is valid only from today until its `expires` date, at most 90 days ahead, so no entry can stay
// valid for longer than 90 days after it was added. scripts/check-frontend.py applies the same
// format rules (rule 9) in CI.
import { spawnSync } from 'node:child_process';
import { readFileSync } from 'node:fs';
import { parseArgs } from 'node:util';

const BLOCKING_SEVERITIES = new Set(['high', 'critical']);
const EXCEPTION_FIELDS = ['advisory', 'package', 'version', 'reason', 'compensatingControls', 'owner', 'reviewBy', 'expires'];
const ADVISORY_ID = /^GHSA(?:-[23456789cfghjmpqrvwx]{4}){3}$/;
const EXACT_VERSION = /^\d+\.\d+\.\d+(?:-[0-9A-Za-z.-]+)?$/;
const ISO_DATE = /^\d{4}-\d{2}-\d{2}$/;
const MAXIMUM_EXCEPTION_DAYS = 90;
const DAY_MS = 86_400_000;

function parseDate(value) {
  if (typeof value !== 'string' || !ISO_DATE.test(value)) {
    return null;
  }
  const time = Date.parse(`${value}T00:00:00Z`);
  return Number.isNaN(time) || new Date(time).toISOString().slice(0, 10) !== value ? null : time;
}

/** Returns [valid exceptions, problems] for the parsed audit-exceptions.json value. */
function validateExceptions(entries, today) {
  if (!Array.isArray(entries)) {
    return [[], ['audit-exceptions.json must be a JSON array']];
  }
  const valid = [];
  const problems = [];
  entries.forEach((entry, index) => {
    const label = `audit-exceptions.json entry ${index}`;
    if (entry === null || typeof entry !== 'object' || Array.isArray(entry)) {
      problems.push(`${label}: not an object`);
      return;
    }
    const missing = EXCEPTION_FIELDS.filter((field) => typeof entry[field] !== 'string' || entry[field].trim() === '');
    const unknown = Object.keys(entry).filter((field) => !EXCEPTION_FIELDS.includes(field));
    const entryProblems = [];
    if (missing.length > 0) entryProblems.push(`missing or empty ${missing.join(', ')}`);
    if (unknown.length > 0) entryProblems.push(`unknown field ${unknown.join(', ')}`);
    if (missing.length === 0) {
      const expires = parseDate(entry.expires);
      const reviewBy = parseDate(entry.reviewBy);
      if (!ADVISORY_ID.test(entry.advisory)) entryProblems.push(`advisory ${entry.advisory} is not a GHSA ID`);
      if (!EXACT_VERSION.test(entry.version)) entryProblems.push(`version ${entry.version} is not exact`);
      if (expires === null) entryProblems.push(`expires ${entry.expires} is not a YYYY-MM-DD date`);
      if (reviewBy === null) entryProblems.push(`reviewBy ${entry.reviewBy} is not a YYYY-MM-DD date`);
      if (expires !== null && expires < today) entryProblems.push(`expired on ${entry.expires}`);
      if (expires !== null && expires > today + MAXIMUM_EXCEPTION_DAYS * DAY_MS) {
        entryProblems.push(`expires ${entry.expires} is more than ${MAXIMUM_EXCEPTION_DAYS} days ahead`);
      }
      if (expires !== null && reviewBy !== null && reviewBy > expires) entryProblems.push('reviewBy is after expires');
    }
    if (entryProblems.length > 0) {
      problems.push(`${label} (${entry.advisory ?? 'no advisory'}): ${entryProblems.join('; ')}`);
    } else {
      valid.push(entry);
    }
  });
  return [valid, problems];
}

/** Returns the HIGH and CRITICAL findings of an npm audit report (auditReportVersion 2). */
function blockingFindings(report, lock) {
  if (report === null || typeof report !== 'object' || report.auditReportVersion !== 2
      || report.vulnerabilities === null || typeof report.vulnerabilities !== 'object') {
    throw new Error('not an npm audit report (auditReportVersion 2)');
  }
  const packages = lock?.packages ?? {};
  const findings = [];
  for (const [name, vulnerability] of Object.entries(report.vulnerabilities)) {
    // Only advisories reported on the package itself; entries whose `via` names another package
    // are the effects of that package's advisory and are decided there.
    const advisories = (vulnerability.via ?? []).filter(
      (via) => via !== null && typeof via === 'object' && BLOCKING_SEVERITIES.has(via.severity));
    for (const advisory of advisories) {
      const id = String(advisory.url ?? '').match(/GHSA(?:-[0-9a-z]{4}){3}$/)?.[0] ?? `npm-${advisory.source}`;
      for (const node of vulnerability.nodes ?? []) {
        findings.push({ advisory: id, package: name, version: packages[node]?.version ?? 'unknown', node,
          severity: advisory.severity, title: advisory.title ?? '' });
      }
    }
  }
  return findings;
}

function runAudit() {
  const audit = spawnSync('npm', ['audit', '--json', '--audit-level=high'], { encoding: 'utf8', maxBuffer: 64 * 1024 * 1024 });
  if (audit.error) {
    throw new Error(`npm audit could not run: ${audit.error.message}`);
  }
  return audit.stdout;
}

function main() {
  const { values } = parseArgs({
    options: {
      'audit-report': { type: 'string' },
      exceptions: { type: 'string', default: 'audit-exceptions.json' },
      lock: { type: 'string', default: 'package-lock.json' },
      today: { type: 'string' },
    },
  });
  const today = parseDate(values.today ?? new Date().toISOString().slice(0, 10));
  if (today === null) {
    console.error(`audit-gate: --today ${values.today} is not a YYYY-MM-DD date`);
    return 2;
  }
  let findings;
  try {
    const text = values['audit-report'] ? readFileSync(values['audit-report'], 'utf8') : runAudit();
    const report = JSON.parse(text);
    if (report?.error) {
      throw new Error(`npm audit failed: ${report.error.summary ?? report.error.code ?? 'unknown error'}`);
    }
    findings = blockingFindings(report, JSON.parse(readFileSync(values.lock, 'utf8')));
    const counts = report.metadata?.vulnerabilities ?? {};
    console.log(`npm audit: ${Object.entries(counts).map(([level, count]) => `${level} ${count}`).join(', ')}`);
  } catch (error) {
    console.error(`audit-gate: NOT VERIFIED: ${error instanceof Error ? error.message : String(error)}`);
    return 2;
  }
  const [exceptions, problems] = validateExceptions(JSON.parse(readFileSync(values.exceptions, 'utf8')), today);
  const covered = (finding) => exceptions.some((entry) => entry.advisory === finding.advisory
    && entry.package === finding.package && entry.version === finding.version);
  const blocking = findings.filter((finding) => !covered(finding));
  for (const finding of findings.filter(covered)) {
    console.log(`excepted: ${finding.advisory} ${finding.severity} ${finding.package}@${finding.version} (${finding.node})`);
  }
  for (const entry of exceptions.filter((entry) => !findings.some((finding) => finding.advisory === entry.advisory
    && finding.package === entry.package && finding.version === entry.version))) {
    console.log(`unused exception (remove it): ${entry.advisory} ${entry.package}@${entry.version}`);
  }
  for (const problem of problems) {
    console.error(`FAIL: ${problem}`);
  }
  for (const finding of blocking) {
    console.error(`FAIL: ${finding.advisory} ${finding.severity} ${finding.package}@${finding.version} (${finding.node}): ${finding.title}`);
  }
  const failed = problems.length > 0 || blocking.length > 0;
  console.log(`${failed ? 'FAIL' : 'OK'}: ${blocking.length} HIGH/CRITICAL findings without a valid exception, `
    + `${problems.length} exception problems`);
  return failed ? 1 : 0;
}

process.exitCode = main();
