import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import path from 'node:path';
import { describe, test } from 'node:test';
import { fileURLToPath } from 'node:url';

import { runRowAction } from '#components/InvitationTable/row-actions.ts';
import type { RowActions, RowActionTarget } from '#components/InvitationTable/row-actions.ts';
import type { FormState, InvitationFormState } from '#lib/form-state.ts';
import { parseId, parseInvitation } from '#server/forms.ts';

// The invitations table's Resend and Revoke (design E.7, docs/EMAIL_PLAN.md section 10.2; features
// review L4): what a confirmed action sends to the page's Server Actions, checked with those
// actions' own form parsers, and the message it shows. Which rows show Resend, and which row a
// confirmation acts on, is the binding in InvitationTable.tsx and the invitations page, read from
// their source (the unit tests render no React tree); the permission itself is canResendInvitation
// (test/permissions.test.ts).

const VIEWER_INVITATION: RowActionTarget = { id: '5d1c6f0e-3b7a-4c2e-9f1d-2a8b4c6e8f10', email: 'chen@acme.example', role: 'viewer' };
const DEVELOPER_INVITATION: RowActionTarget = { id: '0b9e2d4f-6a8c-4e1b-8d3f-5c7a9e1b3d50', email: 'dan@acme.example', role: 'developer' };

const SOURCE = fileURLToPath(new URL('../src/', import.meta.url));

interface Call {
  readonly action: 'revoke' | 'resend';
  readonly formData: FormData;
}

/** Server Actions that record the form data they receive and answer with the given states. */
function recordingActions(answers: { readonly revoke?: FormState; readonly resend?: InvitationFormState } = {}): {
  readonly actions: RowActions;
  readonly calls: Call[];
} {
  const calls: Call[] = [];
  return {
    calls,
    actions: {
      revoke: (formData) => {
        calls.push({ action: 'revoke', formData });
        return Promise.resolve(answers.revoke ?? { status: 'success' });
      },
      resend: (formData) => {
        calls.push({ action: 'resend', formData });
        return Promise.resolve(answers.resend ?? { status: 'success' });
      },
    },
  };
}

function fieldNames(formData: FormData): string[] {
  return [...formData.keys()];
}

// ==================== RESEND TESTS ====================

describe('runRowAction resend', () => {
  const resent: ReadonlyArray<readonly [name: string, invitation: RowActionTarget]> = [
    ['givenResendConfirmedForViewerInvitation_whenRun_thenCreationActionGetsThatRowsAddressAndRole', VIEWER_INVITATION],
    ['givenResendConfirmedForDeveloperInvitation_whenRun_thenCreationActionGetsThatRowsAddressAndRole', DEVELOPER_INVITATION],
  ];
  for (const [name, invitation] of resent) {
    test(name, async () => {
      // Given
      const { actions, calls } = recordingActions();

      // When
      await runRowAction('resend', invitation, actions);

      // Then: one call, to the creation action only, whose parser reads the row's address and role
      // (a new invitation to them replaces the open one); the invitation's ID is not sent
      assert.deepEqual(calls.map((call) => call.action), ['resend']);
      const [call] = calls;
      assert.ok(call !== undefined);
      assert.deepEqual(fieldNames(call.formData), ['email', 'role']);
      assert.deepEqual(parseInvitation(call.formData), { ok: true, value: { email: invitation.email, role: invitation.role } });
    });
  }

  test('givenResendAccepted_whenRun_thenStatusSaysSentAgainAndTheEarlierLinkStopped', async () => {
    // Given
    const { actions } = recordingActions({ resend: { status: 'success' } });

    // When
    const outcome = await runRowAction('resend', VIEWER_INVITATION, actions);

    // Then
    assert.deepEqual(outcome, { kind: 'done', status: 'Invitation sent to chen@acme.example again. The earlier link no longer works.' });
  });

  const refusals: ReadonlyArray<readonly [name: string, answer: InvitationFormState, message: string]> = [
    [
      'givenResendRefusedWithASentence_whenRun_thenTheDialogShowsIt',
      { status: 'error', message: 'Too many requests. Try again in 30 seconds.' },
      'Too many requests. Try again in 30 seconds.',
    ],
    ['givenResendRefusedWithoutASentence_whenRun_thenTheDialogSaysNotSentAgain', { status: 'error' }, 'The invitation was not sent again.'],
  ];
  for (const [name, answer, message] of refusals) {
    test(name, async () => {
      // Given
      const { actions } = recordingActions({ resend: answer });

      // When
      const outcome = await runRowAction('resend', VIEWER_INVITATION, actions);

      // Then: the dialog stays open with the error; no status message
      assert.deepEqual(outcome, { kind: 'error', message });
    });
  }
});

// ==================== REVOKE TESTS ====================

describe('runRowAction revoke', () => {
  test('givenRevokeConfirmed_whenRun_thenRevocationActionGetsTheInvitationIdOnly', async () => {
    // Given
    const { actions, calls } = recordingActions();

    // When
    const outcome = await runRowAction('revoke', DEVELOPER_INVITATION, actions);

    // Then
    assert.deepEqual(calls.map((call) => call.action), ['revoke']);
    const [call] = calls;
    assert.ok(call !== undefined);
    assert.deepEqual(fieldNames(call.formData), ['invitationId']);
    assert.equal(parseId(call.formData, 'invitationId'), DEVELOPER_INVITATION.id);
    assert.deepEqual(outcome, { kind: 'done', status: 'Invitation for dan@acme.example revoked.' });
  });

  test('givenRevokeRefusedWithoutASentence_whenRun_thenTheDialogSaysNotRevoked', async () => {
    // Given
    const { actions } = recordingActions({ revoke: { status: 'error' } });

    // When
    const outcome = await runRowAction('revoke', DEVELOPER_INVITATION, actions);

    // Then
    assert.deepEqual(outcome, { kind: 'error', message: 'The invitation was not revoked.' });
  });
});

// ==================== COMPONENT AND PAGE WIRING TESTS ====================

describe('InvitationTable resend wiring', () => {
  test('givenInvitationTableSource_whenBound_thenResendShownOnlyForResendableRowsAndConfirmedForThatRow', () => {
    // Given
    const source = readFileSync(path.join(SOURCE, 'components', 'InvitationTable', 'InvitationTable.tsx'), 'utf8');

    // When / Then: the row's Resend button exists only when the row is resendable and opens the
    // dialog for that row; the dialog's confirmation runs the action for the row it was opened for,
    // with the table's own revoke and resend props
    assert.match(
      source,
      /\{row\.resendable \? \(\n\s*<button type="button" className=\{classes\(button\.ghost, button\.compact\)\} onClick=\{\(\) => ask\(row, 'resend'\)\}>\n\s*Resend<span className="visuallyHidden"> the invitation to \{row\.email\}<\/span>\n\s*<\/button>\n\s*\) : null\}/,
    );
    assert.match(source, /function ask\(row: InvitationRow, kind: Pending\['kind'\]\): void \{\n\s*setError\(undefined\);\n\s*setTarget\(\{ row, kind \}\);/);
    assert.match(source, /onConfirm=\{\(\) => \{\n\s*if \(target !== null\) \{\n\s*confirm\(target\);/);
    assert.match(source, /function confirm\(\{ row, kind \}: Pending\): void \{\n\s*startTransition\(async \(\) => \{\n\s*const outcome = await runRowAction\(kind, row, \{ revoke, resend \}\);/);
  });

  test('givenInvitationsPageSource_whenBound_thenResendIsTheCreationActionAndFollowsTheRolesOnly', () => {
    // Given
    const source = readFileSync(path.join(SOURCE, 'app', '(dashboard)', 'organizations', '[organizationId]', 'invitations', 'page.tsx'), 'utf8');

    // When / Then: Resend repeats the creation, and a row is resendable by the actor's role and the
    // invitation's role alone, so neither the invitation's status (Pending, Expired) nor its email's
    // state hides it (design E.7 shows it on a Pending row whose email was Sent and on an Expired row
    // whose email was Not sent)
    assert.match(source, /resend=\{createInvitationAction\}/);
    assert.match(source, /resendable: canResendInvitation\(organization\.role, invitation\.role\),/);
  });
});
