// Unit tests of the quickstart's commands (scripts/lib/quickstart.ts and scripts/check-quickstart.ts,
// docs/DEVELOPER_DOCS_PLAN.md Section 5.3): fixture pages built like the real one, against the
// repository's public projection.
import assert from 'node:assert/strict';
import { describe, test } from 'node:test';
import { check } from '../scripts/check-quickstart.ts';
import { executedText, isPageCommand, quickstartCommands, type QuickstartCommand } from '../scripts/lib/quickstart.ts';
import { origins, wireContract } from '../src/brand.ts';
import { reference } from '../src/reference/model.ts';

const MODEL = reference();

const COMMANDS: Record<string, string> = {
  environment: `export API_BASE='${origins.api}' API_KEY='${wireContract.apiKeyPlaceholder}' IDEMPOTENCY_KEY='order-1234-created'`,
  'send-event': [
    'curl --fail-with-body --silent --show-error \\',
    '  --request POST "$API_BASE/v1/events" \\',
    '  --header "X-Api-Key: $API_KEY" \\',
    "  --header 'Content-Type: application/json' \\",
    '  --header "Idempotency-Key: $IDEMPOTENCY_KEY" \\',
    `  --data '{"eventType":"order.created","data":{"amount":"10.00","currency":"EUR"}}'`,
  ].join('\n'),
  'captured-request': "export WEBHOOK_SECRET='whsec_<your secret>' WEBHOOK_ID='<webhook-id>' WEBHOOK_TIMESTAMP='<webhook-timestamp>' WEBHOOK_SIGNATURE='<webhook-signature>'",
  verify: `sh verify.sh "$WEBHOOK_SECRET" "$WEBHOOK_ID" "$WEBHOOK_TIMESTAMP" body.json "$WEBHOOK_SIGNATURE" && echo 'signature verified'`,
};

/** A code block as Expressive Code writes it: the copy button's data-code with entities and U+007F line breaks. */
function block(id: string, code: string, copyButtons = 1): string {
  const encoded = code.replaceAll('&', '&#x26;').replaceAll('"', '&#x22;').replaceAll("'", '&#x27;').replaceAll('\n', '\u007f');
  const buttons = `<button data-code="${encoded}"></button>`.repeat(copyButtons);
  return `<div data-quickstart-command="${id}"><div class="expressive-code"><figure><pre><code>…</code></pre>${buttons}</figure></div></div>`;
}

function pageWith(commands: Record<string, string>, order: string[] = Object.keys(commands)): string {
  return `<!doctype html><html><body><main><ol>${order.map((id) => `<li>${block(id, commands[id]!)}</li>`).join('')}</ol></main></body></html>`;
}

const RUN = {
  API_BASE: 'https://api.localhost',
  API_KEY: 'hr_live_Ab3dEf6hIj9k_abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQ_-',
  WEBHOOK_SECRET: 'whsec_AQIDBAUGBwgJCgsMDQ4PEBESExQVFhcYGRobHB0eHyA=',
  WEBHOOK_ID: 'aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa',
  WEBHOOK_TIMESTAMP: '1735689600',
  WEBHOOK_SIGNATURE: 'v1,16nTrJofVUP1fmPZadIRyOyQcdlPgblX/ZCzXSM4BPc=',
};

function command(id: string): QuickstartCommand {
  const found = quickstartCommands(pageWith(COMMANDS)).commands.find((entry) => entry.id === id);
  assert.ok(found, id);
  return found;
}

describe('quickstart commands', () => {
  // ==================== REQUIRED TEST (DD.3) ====================

  test('givenQuickstartCommandChanged_whenScriptedRun_thenFails', () => {
    // Given: the page's send-event command with another path, which the run would execute as written
    const changed = { ...COMMANDS, 'send-event': COMMANDS['send-event']!.replace('/v1/events"', '/v1/event"') };

    // When
    const problems = check(pageWith(changed), MODEL);

    // Then: the run's preflight (this check) refuses the page before any command runs
    assert.ok(problems.some((problem) => problem.includes('POST /v1/event is not an operation of the public API')), problems.join('\n'));
  });

  // ==================== EXTRACTION TESTS ====================

  test('givenThePageCommands_whenChecked_thenNoProblems', () => {
    // When
    const { commands, problems } = quickstartCommands(pageWith(COMMANDS));

    // Then: four commands, decoded exactly as a reader copies them
    assert.deepEqual(problems, []);
    assert.deepEqual(commands.map((entry) => entry.text), Object.values(COMMANDS));
    assert.deepEqual(check(pageWith(COMMANDS), MODEL), []);
  });

  test('givenMissingBlock_whenExtracted_thenFails', () => {
    // Given
    const three = Object.fromEntries(Object.entries(COMMANDS).filter(([id]) => id !== 'verify'));

    // When
    const { problems } = quickstartCommands(pageWith(three));

    // Then
    assert.match(problems.join('\n'), /command blocks are \[environment, send-event, captured-request\]/);
  });

  test('givenBlocksOutOfOrder_whenExtracted_thenFails', () => {
    // When
    const { problems } = quickstartCommands(pageWith(COMMANDS, ['send-event', 'environment', 'captured-request', 'verify']));

    // Then
    assert.match(problems.join('\n'), /instead of \[environment, send-event, captured-request, verify\]/);
  });

  test('givenTwoCopyButtonsInOneBlock_whenExtracted_thenFails', () => {
    // Given
    const html = pageWith(COMMANDS).replace(block('verify', COMMANDS.verify!), block('verify', COMMANDS.verify!, 2));

    // When
    const { problems } = quickstartCommands(html);

    // Then
    assert.match(problems.join('\n'), /the block verify has 2 code blocks/);
  });

  test('givenUnknownBlock_whenExtracted_thenFails', () => {
    // When
    const { problems } = quickstartCommands(pageWith({ ...COMMANDS, cleanup: 'rm -rf build' }));

    // Then
    assert.match(problems.join('\n'), /an unknown command block "cleanup"/);
  });

  // ==================== COMMAND TESTS ====================

  test('givenSendEventWithUndeclaredHeader_whenChecked_thenFails', () => {
    // Given
    const changed = { ...COMMANDS, 'send-event': COMMANDS['send-event']!.replace('--header "X-Api-Key: $API_KEY" \\', '--header "X-Api-Key: $API_KEY" \\\n  --header "X-Debug: 1" \\') };

    // When
    const problems = check(pageWith(changed), MODEL);

    // Then
    assert.match(problems.join('\n'), /sends the undeclared header X-Debug/);
  });

  test('givenRealLookingKeyInExportLine_whenChecked_thenFails', () => {
    // Given: a key in place of the documented placeholder
    const changed = { ...COMMANDS, environment: COMMANDS.environment!.replace(wireContract.apiKeyPlaceholder, RUN.API_KEY) };

    // When
    const problems = check(pageWith(changed), MODEL);

    // Then
    assert.match(problems.join('\n'), /sets API_KEY to .* instead of its documented placeholder/);
  });

  test('givenCommandReadingUnsetVariable_whenChecked_thenFails', () => {
    // Given: the verify command reads a variable no export line sets
    const changed = { ...COMMANDS, verify: COMMANDS.verify!.replace('"$WEBHOOK_SIGNATURE"', '"$SIGNATURE"') };

    // When
    const problems = check(pageWith(changed), MODEL);

    // Then
    assert.match(problems.join('\n'), /verify reads \[SIGNATURE, WEBHOOK_ID, WEBHOOK_SECRET, WEBHOOK_TIMESTAMP\]/);
  });

  test('givenVerifyWithoutTheSampleArguments_whenChecked_thenFails', () => {
    // Given
    const changed = { ...COMMANDS, verify: `sh verify.sh "$WEBHOOK_SECRET" "$WEBHOOK_ID" "$WEBHOOK_TIMESTAMP" "$WEBHOOK_SIGNATURE"` };

    // When
    const problems = check(pageWith(changed), MODEL);

    // Then
    assert.match(problems.join('\n'), /verify does not run sh verify\.sh/);
  });

  test('givenVerifyCommandIgnoringItsStatus_whenChecked_thenFails', () => {
    // Given: commands that print the success line whatever verify.sh returns, or run more after it
    const prefix = `sh verify.sh "$WEBHOOK_SECRET" "$WEBHOOK_ID" "$WEBHOOK_TIMESTAMP" body.json "$WEBHOOK_SIGNATURE"`;
    const variants = [
      `${prefix}; echo 'signature verified'`,
      `${prefix} || true; echo 'signature verified'`,
      `${prefix} "$WEBHOOK_TIMESTAMP"; echo 'signature verified'`,
      `${prefix} && echo 'signature verified'; echo 'signature verified'`,
      `${prefix} "$WEBHOOK_TIMESTAMP" "$WEBHOOK_TIMESTAMP" && echo 'signature verified'`,
      prefix,
    ];

    for (const verify of variants) {
      // When
      const problems = check(pageWith({ ...COMMANDS, verify }), MODEL);

      // Then
      assert.match(problems.join('\n'), /verify does not run sh verify\.sh/, verify);
    }
  });

  test('givenVerifyWithOrWithoutTheTimeToCheckAgainst_whenChecked_thenAccepted', () => {
    // Given: the OpenSSL sample's five arguments, and a sixth, the time the timestamp is checked
    // against (the page passes the request's own timestamp, so a captured request still verifies)
    const sixth = `sh verify.sh "$WEBHOOK_SECRET" "$WEBHOOK_ID" "$WEBHOOK_TIMESTAMP" body.json "$WEBHOOK_SIGNATURE" "$WEBHOOK_TIMESTAMP" && echo 'signature verified'`;

    for (const verify of [COMMANDS['verify']!, sixth]) {
      // When
      const page = pageWith({ ...COMMANDS, verify });

      // Then: the check passes, and the run executes the command as written
      assert.deepEqual(check(page, MODEL), []);
      const found = quickstartCommands(page).commands.find((entry) => entry.id === 'verify')!;
      assert.equal(executedText(found, RUN), verify);
      assert.equal(isPageCommand(found, verify, RUN), true);
    }
  });

  // ==================== RUN PLAN TESTS ====================

  test('givenRunValues_whenPlanned_thenOnlyPlaceholdersReplaced', () => {
    // When
    const environment = executedText(command('environment'), RUN);
    const captured = executedText(command('captured-request'), RUN);

    // Then: the values are in place, the idempotency key is the page's, and the reversal gives the page's text
    assert.equal(environment, `export API_BASE='${RUN.API_BASE}' API_KEY='${RUN.API_KEY}' IDEMPOTENCY_KEY='order-1234-created'`);
    assert.ok(isPageCommand(command('environment'), environment, RUN));
    assert.ok(isPageCommand(command('captured-request'), captured, RUN));
    assert.equal(executedText(command('send-event'), RUN), COMMANDS['send-event']);
  });

  test('givenExecutedTextEdited_whenComparedWithThePage_thenNotThePageCommand', () => {
    // Given: a run that changed more than the placeholders
    const edited = executedText(command('environment'), RUN).replace('order-1234-created', 'order-9999-created');

    // When / Then
    assert.equal(isPageCommand(command('environment'), edited, RUN), false);
    assert.equal(isPageCommand(command('send-event'), `${COMMANDS['send-event']!} --insecure`, RUN), false);
  });

  test('givenValueWithAQuote_whenPlanned_thenRefused', () => {
    // When / Then: a value can never add a word or a quote to a command
    assert.throws(() => executedText(command('captured-request'), { ...RUN, WEBHOOK_ID: "x' ; rm -rf / ; '" }), /not shell-safe/);
  });
});
