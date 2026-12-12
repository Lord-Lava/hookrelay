// Runs samples/node/receiver.mjs as a child process on the container's loopback and sends it raw
// HTTP requests signed with a synthetic secret, then checks what it logged: one line per delivery,
// every character outside printable ASCII escaped, and no log line forged through CR/LF in a header
// (Node's HTTP parser refuses that request with 400 before the receiver's code runs). Prints
// "PASS <case>" or "FAIL <case>" per case (scripts/run-samples.ts compares the names).
import { spawn } from 'node:child_process';
import { createHmac } from 'node:crypto';
import { connect } from 'node:net';
import { setTimeout as delay } from 'node:timers/promises';

const [receiverPath] = process.argv.slice(2);
const PORT = 18080;
// Synthetic test key, never a real secret.
const KEY = Buffer.from('receiver-harness-synthetic-key-not-a-credential');
const SECRET = `whsec_${KEY.toString('base64')}`;
const BODY = Buffer.from('{"type":"harness.test"}');
// Node's HTTP parser rejects a header line without a colon, so the CR/LF request never reaches the
// receiver's code.
const CRLF_STATUS = 400;

/** The receiver's own escaping, for the harness's failure output (no raw control character). */
function printable(value) {
  return JSON.stringify(value).replace(/[^\x20-\x7e]/g,
    (character) => `\\u${character.charCodeAt(0).toString(16).padStart(4, '0')}`);
}

function signature(id, timestamp) {
  return `v1,${createHmac('sha256', KEY).update(`${id}.${timestamp}.`).update(BODY).digest('base64')}`;
}

/** Sends one request whose webhook-id header is the given bytes; resolves to the status code or null. */
function send(idBytes, signedId) {
  const timestamp = String(Math.floor(Date.now() / 1000));
  const request = Buffer.concat([
    Buffer.from(`POST / HTTP/1.1\r\nHost: 127.0.0.1\r\nContent-Type: application/json\r\nContent-Length: ${BODY.length}\r\n`
      + 'Connection: close\r\nwebhook-id: ', 'latin1'),
    idBytes,
    Buffer.from(`\r\nwebhook-timestamp: ${timestamp}\r\nwebhook-signature: ${signature(signedId, timestamp)}\r\n\r\n`, 'latin1'),
    BODY,
  ]);
  return new Promise((resolve) => {
    let response = '';
    const socket = connect(PORT, '127.0.0.1', () => socket.end(request));
    socket.setEncoding('latin1');
    socket.on('data', (chunk) => { response += chunk; });
    socket.on('error', () => resolve(null));
    socket.on('close', () => resolve(Number(/^HTTP\/1\.1 (\d{3})/.exec(response)?.[1]) || null));
  });
}

async function listening() {
  for (let attempt = 0; attempt < 100; attempt += 1) {
    const ready = await new Promise((resolve) => {
      const socket = connect(PORT, '127.0.0.1', () => { socket.destroy(); resolve(true); });
      socket.on('error', () => resolve(false));
    });
    if (ready) return true;
    await delay(100);
  }
  return false;
}

const child = spawn(process.execPath, [receiverPath], {
  env: { WEBHOOK_SECRET: SECRET, PORT: String(PORT) },
  stdio: ['ignore', 'pipe', 'inherit'],
});
let logged = '';
child.stdout.setEncoding('utf8');
child.stdout.on('data', (chunk) => { logged += chunk; });

const results = new Map();
if (!(await listening())) {
  console.log('FAIL receiver did not listen');
  child.kill();
  process.exit(1);
}
// 1. A signed delivery, sent twice: acknowledged both times, logged once.
const once = [await send(Buffer.from('msg_once', 'latin1'), 'msg_once'), await send(Buffer.from('msg_once', 'latin1'), 'msg_once')];
// 2. C1 control characters (bytes 0x85 and 0x9b: NEL and CSI), which HTTP allows as obs-text.
// Also 0xE9 (e with acute accent, U+00E9 as HTTP header text): not a control character, but outside
// printable ASCII, so a regression to an escaping list limited to control characters would log it raw.
const controlBytes = Buffer.from([...Buffer.from('msg_', 'latin1'), 0xe9, 0x85, 0x9b, ...Buffer.from('[2J', 'latin1')]);
const controlStatus = await send(controlBytes, controlBytes.toString('latin1'));
// 3. CR/LF in the id: a second header line that would read as a log line if it reached the log.
const forged = 'received delivery "forged"';
const crlfId = `msg_crlf\r\n${forged}`;
const crlfStatus = await send(Buffer.from(crlfId, 'latin1'), crlfId);

child.kill('SIGTERM');
await new Promise((resolve) => child.on('exit', resolve));
const lines = logged.split('\n').filter((line) => line !== '');
// Printable ASCII only: any other character is escaped as \uXXXX.
const wellFormed = /^received delivery "(?:[\x20\x21\x23-\x5b\x5d-\x7e]|\\u[0-9a-f]{4}|\\["\\/bfnrt])*"$/;

results.set('givenSignedDelivery_whenReceivedTwice_thenAcknowledgedAndLoggedOnce',
  once.every((status) => status === 204) && lines.filter((line) => line === 'received delivery "msg_once"').length === 1);
results.set('givenC1ControlCharactersInSignedWebhookId_whenLogged_thenEscaped',
  controlStatus === 204 && lines.includes('received delivery "msg_\\u00e9\\u0085\\u009b[2J"'));
results.set('givenCrLfInWebhookId_whenSent_thenRefusedBeforeLoggingAndNoForgedLine',
  crlfStatus === CRLF_STATUS && !lines.includes(forged) && lines.every((line) => wellFormed.test(line)));

let failures = 0;
for (const [name, passed] of results) {
  failures += passed ? 0 : 1;
  console.log(`${passed ? 'PASS' : 'FAIL'} ${name}`);
}
if (failures > 0) console.log(`statuses: ${JSON.stringify({ once, controlStatus, crlfStatus })}; logged: ${printable(lines)}`);
process.exitCode = failures === 0 ? 0 : 1;
