import assert from 'node:assert/strict';
import { readFileSync, readdirSync } from 'node:fs';
import { resolve } from 'node:path';
import { pathToFileURL } from 'node:url';
import { Script } from 'node:vm';

// Usage: node postman/check-collections.mjs [directory]. The directory defaults to postman/.
// A relative directory is resolved against the current working directory. It must hold the
// collections and an environments/ directory with the four environment templates.
const root = process.argv[2] ? pathToFileURL(`${resolve(process.argv[2])}/`) : new URL('./', import.meta.url);
const read = (name, base = root) => JSON.parse(readFileSync(new URL(name.replaceAll('%', '%25'), base), 'utf8'));
// Cross-project tests use a resource that really exists in the other project (remediation step R7.3
// adds deliveries and events to the endpoints of the first collections).
const FOREIGN_RESOURCES = ['{{foreignEndpointId}}', '{{foreignDeliveryId}}', '{{foreignEventId}}'];
// Destinations come from the environment (destination_base_url): the CI smoke points them at its
// receiver container; a literal third-party address would be called once the dispatcher runs.
const LITERAL_DESTINATION = 'https://8.8.8.8';

// The collection that may run against any environment: GET and HEAD only, no body, no
// idempotency key, no loops, no requests sent from scripts.
const READ_ONLY_COLLECTION = 'HookRelay%20Read-only%20Smoke.postman_collection.json';
const READ_ONLY_METHODS = ['GET', 'HEAD'];
// Every other collection mutates data and runs only where environment_kind is local or staging.
const RUNNABLE_KINDS = ['local', 'staging'];
const REFUSED_KINDS = ['beta', 'production', undefined, '', 'unknown', 'Local', 'staging '];

// Environment templates (postman/README.md, Environments): one file per kind, the same variables in
// each, secrets and non-local hosts as PLACEHOLDER_ values only.
const ENVIRONMENT_FILES = {
  local: 'HookRelay%20Local.postman_environment.json',
  staging: 'HookRelay%20Staging.postman_environment.json',
  beta: 'HookRelay%20Beta.postman_environment.json',
  production: 'HookRelay%20Production.postman_environment.json',
};
const ENVIRONMENT_KEYS = ['base_url', 'management_url', 'api_key', 'other_api_key', 'project_id',
  'destination_base_url', 'delivery_receiver', 'environment_kind'];
// Values that identify or authenticate a tenant: always placeholders in committed files.
const SECRET_KEYS = ['api_key', 'other_api_key', 'project_id'];
const SECRET_LIKE = /key|secret|token|password/i;
const PLACEHOLDER = 'PLACEHOLDER_';
const LOCAL_HOSTS = ['localhost', '127.0.0.1', '[::1]'];
const URL_VALUE = /^[A-Za-z][A-Za-z0-9+.-]*:\/\/([^/?#]*)/;

function scriptSource(events, listen) {
  return (events ?? []).filter(event => event.listen === listen).map(event => event.script.exec.join('\n')).join('\n');
}

// Runs a collection-level pre-request script against a stub of the Postman sandbox API and records
// what it did: failed pm.test assertions, pm.execution.skipRequest() and setNextRequest(null).
function runPrerequest(source, environment) {
  const record = { failedTests: [], skipped: false, nextRequest: undefined, error: undefined };
  const variables = new Map();
  const pm = {
    environment: { get: key => environment[key] },
    variables: {
      get: key => (variables.has(key) ? variables.get(key) : environment[key]),
      set: (key, value) => variables.set(key, value),
      replaceIn: text => text.replaceAll('{{$guid}}', '00000000-0000-4000-8000-000000000000'),
    },
    test: (name, assertion) => {
      try { assertion(); } catch (failure) { record.failedTests.push(`${name}: ${failure.message}`); }
    },
    execution: {
      skipRequest: () => { record.skipped = true; },
      setNextRequest: next => { record.nextRequest = next; },
    },
  };
  try {
    new Script(source).runInNewContext({ pm, console: { log() {} } });
  } catch (failure) {
    record.error = failure.message;
  }
  return record;
}

function environmentWith(kind, credentials) {
  const environment = {
    base_url: 'http://localhost:8080', management_url: 'http://localhost:9090', api_key: credentials.a,
    other_api_key: credentials.b, project_id: credentials.project, destination_base_url: 'https://receiver.example',
    delivery_receiver: 'false',
  };
  if (kind !== undefined) environment.environment_kind = kind;
  return environment;
}

// The guard must stop a run before the first request for every kind other than local and staging,
// even with placeholder credentials (so it runs before any other check), and must let local and
// staging runs through.
function checkRunGuard(name, collection) {
  const source = scriptSource(collection.event, 'prerequest');
  const guard = 'the collection-level pre-request script must stop the run (a failing pm.test, ' +
    'pm.execution.setNextRequest(null) and pm.execution.skipRequest(); postman/README.md, Run guard)';
  const placeholders = { a: 'PLACEHOLDER_PROJECT_A_KEY', b: 'PLACEHOLDER_PROJECT_B_KEY', project: 'PLACEHOLDER_PROJECT_A_ID' };
  for (const kind of REFUSED_KINDS) {
    const run = runPrerequest(source, environmentWith(kind, placeholders));
    const label = kind === undefined ? 'missing' : JSON.stringify(kind);
    assert(run.error === undefined, `${name}: run guard: ${guard} when environment_kind is ${label} before anything else throws (threw: ${run.error})`);
    assert(run.skipped && run.nextRequest === null && run.failedTests.length > 0,
      `${name}: run guard: ${guard} when environment_kind is ${label}`);
  }
  const synthetic = { a: 'hr_live_guardaa_synthetic', b: 'hr_live_guardbb_synthetic', project: '22222222-2222-4222-8222-222222222222' };
  for (const kind of RUNNABLE_KINDS) {
    const run = runPrerequest(source, environmentWith(kind, synthetic));
    assert(run.error === undefined && !run.skipped && run.failedTests.length === 0,
      `${name}: run guard: environment_kind ${JSON.stringify(kind)} must be allowed to run (${run.error ?? run.failedTests.join('; ')})`);
  }
}

// A setNextRequest call whose argument is not null, whatever the spacing: a read-only run never
// jumps to another request or repeats one.
const LOOPING_NEXT_REQUEST = /setNextRequest\s*\((?!\s*null\s*\))/;

// Folder scripts run for every request inside the folder, so they obey the same rules.
function checkReadOnlyFolder(folder) {
  const scripts = (folder.event ?? []).map(event => event.script.exec.join('\n')).join('\n');
  assert(!/sendRequest/.test(scripts) && !LOOPING_NEXT_REQUEST.test(scripts),
    `${folder.name}: read-only folder scripts must not send requests or loop`);
}

function checkReadOnlyRequest(item, request, scripts) {
  assert(READ_ONLY_METHODS.includes(request.method),
    `${item.name}: the read-only collection may send only ${READ_ONLY_METHODS.join(' or ')} requests (found ${request.method})`);
  const body = request.body;
  assert(!body || body.mode === 'none' || (body.mode === 'raw' && !body.raw),
    `${item.name}: the read-only collection sends no request body (found mode ${body?.mode})`);
  assert(!(request.header ?? []).some(header => header.key.toLowerCase() === 'idempotency-key'),
    `${item.name}: the read-only collection sends no Idempotency-Key`);
  assert(!/sendRequest/.test(scripts), `${item.name}: read-only scripts must not send requests (pm.sendRequest)`);
  assert(!LOOPING_NEXT_REQUEST.test(scripts), `${item.name}: read-only scripts must not loop (setNextRequest other than null)`);
}

let requests = 0;
const collections = readdirSync(root).filter(name => name.endsWith('.postman_collection.json'));
assert(collections.includes(READ_ONLY_COLLECTION), `missing ${READ_ONLY_COLLECTION}`);
for (const name of collections) {
  const collection = read(name);
  const readOnly = name === READ_ONLY_COLLECTION;
  const visit = items => {
    for (const item of items) {
      if (item.item) {
        for (const event of item.event ?? []) new Script(event.script.exec.join('\n'), { filename: `${name}: ${item.name}` });
        if (readOnly) checkReadOnlyFolder(item);
        visit(item.item);
        continue;
      }
      requests++;
      const request = item.request;
      const url = typeof request.url === 'string' ? request.url : request.url.raw;
      // The API on base_url; Actuator only on the private management listener (ADR-022).
      const management = url.startsWith('{{management_url}}/');
      assert(url.startsWith('{{base_url}}/') || management, `${item.name}: unexpected request host`);
      if (management) assert(url.startsWith('{{management_url}}/actuator/'), `${item.name}: management requests are Actuator only`);
      else assert(!url.startsWith('{{base_url}}/actuator'), `${item.name}: Actuator is not served on the API listener`);
      if (request.body?.mode === 'raw') {
        JSON.parse(request.body.raw);
        assert(!request.body.raw.includes(LITERAL_DESTINATION), `${item.name}: use {{destination_base_url}} instead of ${LITERAL_DESTINATION}`);
      }
      for (const event of item.event ?? []) {
        const source = event.script.exec.join('\n');
        new Script(source, { filename: `${name}: ${item.name}` });
        assert(!source.includes(LITERAL_DESTINATION), `${item.name}: scripts must build destinations from destination_base_url`);
      }
      assert(item.event?.some(event => event.listen === 'test'), `${item.name}: missing assertions`);
      if (item.name.startsWith('Cross-project')) {
        assert(FOREIGN_RESOURCES.some(variable => url.includes(variable)), `${item.name}: must use an existing foreign resource`);
        assert(request.header.some(h => h.key === 'X-Api-Key' && h.value === '{{api_key}}'));
      }
      if (readOnly) {
        checkReadOnlyRequest(item, request, (item.event ?? []).map(event => event.script.exec.join('\n')).join('\n'));
      }
    }
  };
  for (const event of collection.event ?? []) new Script(event.script.exec.join('\n'));
  if (readOnly) {
    const scripts = (collection.event ?? []).map(event => event.script.exec.join('\n')).join('\n');
    assert(!/sendRequest/.test(scripts) && !LOOPING_NEXT_REQUEST.test(scripts),
      `${name}: read-only collection scripts must not send requests or loop`);
  } else {
    checkRunGuard(name, collection);
  }
  visit(collection.item);
}

const environmentsDirectory = new URL('environments/', root);
const environmentFiles = readdirSync(environmentsDirectory).filter(name => name.endsWith('.postman_environment.json'));
for (const file of Object.values(ENVIRONMENT_FILES)) {
  assert(environmentFiles.includes(file), `environments/${file}: missing environment template`);
}
for (const file of environmentFiles) {
  const where = `environments/${file}`;
  const values = read(file, environmentsDirectory).values;
  const keys = values.map(entry => entry.key);
  assert.equal(new Set(keys).size, keys.length, `${where}: a variable is defined twice`);
  for (const key of ENVIRONMENT_KEYS) assert(keys.includes(key), `${where}: missing required variable ${key}`);
  for (const key of keys) assert(ENVIRONMENT_KEYS.includes(key), `${where}: unexpected variable ${key} (allowed: ${ENVIRONMENT_KEYS.join(', ')})`);
  const value = Object.fromEntries(values.map(entry => [entry.key, entry.value]));
  for (const entry of values) {
    assert(typeof entry.value === 'string' && entry.enabled === true, `${where}: ${entry.key} must be an enabled string value`);
  }
  const kind = value.environment_kind;
  assert(Object.hasOwn(ENVIRONMENT_FILES, kind),
    `${where}: environment_kind must be one of ${Object.keys(ENVIRONMENT_FILES).join(', ')} (found ${JSON.stringify(kind)})`);
  assert.equal(file, ENVIRONMENT_FILES[kind], `${where}: environment_kind ${kind} belongs in environments/${ENVIRONMENT_FILES[kind]}`);
  for (const entry of values) {
    if (SECRET_KEYS.includes(entry.key) || SECRET_LIKE.test(entry.key) || entry.type === 'secret') {
      assert(entry.value.startsWith(PLACEHOLDER),
        `${where}: ${entry.key} must be a ${PLACEHOLDER} value; enter real values only as Postman current values, never commit them`);
    }
    const url = URL_VALUE.exec(entry.value);
    if (!url) continue;
    const host = url[1].replace(/^.*@/, '').replace(/:\d+$/, '');
    // The documented no-dispatcher destination (postman/README.md) of the local template only.
    const localSentinel = kind === 'local' && entry.key === 'destination_base_url' && entry.value === LITERAL_DESTINATION &&
      value.delivery_receiver === 'false';
    assert(LOCAL_HOSTS.includes(host.toLowerCase()) || host.startsWith(PLACEHOLDER) || localSentinel,
      `${where}: ${entry.key} host ${host} is not local (${LOCAL_HOSTS.join(', ')}); a deployed host must be a ${PLACEHOLDER} value`);
  }
}
console.log(`Validated JSON bodies and scripts for ${requests} collection requests, the run guard of ` +
  `${collections.length - 1} mutating collections and ${environmentFiles.length} environment templates.`);
