import assert from 'node:assert/strict';
import { describe, test } from 'node:test';

import { holdsSecret, redactedUrl, secretForms } from '../e2e/secret-forms.ts';

// The secret matcher of the e2e network log (F.6 tests review T1): a signing secret ends in `=` and
// may hold `+` and `/`, so an encoded leak in a URL, a form body or a header must be caught too.

const SECRET = 'whsec_AQ+DBAUG/wgJCgsMDQ4PEBESExQVFhcYGRobHB0eHyA=';

// ==================== MATCHING TESTS ====================

describe('secret forms', () => {
  const leaks: ReadonlyArray<readonly [name: string, text: string]> = [
    ['givenSecretAsWritten_whenMatched_thenCaught', `{"signingSecret":"${SECRET}"}`],
    ['givenSecretPercentEncodedInUrl_whenMatched_thenCaught', `https://app.localhost/projects?secret=${encodeURIComponent(SECRET)}`],
    ['givenSecretWithLowerCaseHexInLocation_whenMatched_thenCaught', `location: /x?s=${encodeURIComponent(SECRET).replace(/%[0-9A-F]{2}/g, (escape) => escape.toLowerCase())}`],
    ['givenSecretFormEncodedInBody_whenMatched_thenCaught', new URLSearchParams({ note: 'a b', secret: SECRET }).toString()],
    ['givenSecretPercentEncodedInSetCookie_whenMatched_thenCaught', `set-cookie: leak=${encodeURIComponent(SECRET)}; Path=/; Secure`],
  ];
  for (const [name, text] of leaks) {
    test(name, () => {
      // Given / When / Then
      assert.equal(holdsSecret(text, SECRET), true);
    });
  }

  test('givenOtherSecret_whenMatched_thenNotCaught', () => {
    // Given / When / Then
    assert.equal(holdsSecret(`secret=${encodeURIComponent(SECRET.replace('AQ', 'BQ'))}`, SECRET), false);
  });

  test('givenSecretWithReservedCharacters_whenFormsListed_thenEncodedVariantsDiffer', () => {
    // Given / When
    const forms = secretForms(SECRET);

    // Then: as written, %2B/%2F/%3D in upper and lower case, and the form encoding
    assert.deepEqual(forms, [
      SECRET,
      'whsec_AQ%2BDBAUG%2FwgJCgsMDQ4PEBESExQVFhcYGRobHB0eHyA%3D',
      'whsec_AQ%2bDBAUG%2fwgJCgsMDQ4PEBESExQVFhcYGRobHB0eHyA%3d',
    ]);
  });
});

// ==================== URL REDACTION TESTS ====================

describe('redacted URLs', () => {
  const cases: ReadonlyArray<readonly [name: string, url: string, expected: string]> = [
    ['givenEndSessionUrlWithIdTokenHint_whenRedacted_thenOriginAndPathOnly', 'https://auth.localhost/realms/hookrelay/protocol/openid-connect/logout?id_token_hint=eyJh.eyJi.c&client_id=x', 'https://auth.localhost/realms/hookrelay/protocol/openid-connect/logout?…'],
    ['givenInvitationLinkWithTokenFragment_whenRedacted_thenFragmentDropped', 'https://app.localhost/invitations/accept#token=hri_abc', 'https://app.localhost/invitations/accept?…'],
    ['givenUrlWithoutQuery_whenRedacted_thenUnchanged', 'https://app.localhost/account', 'https://app.localhost/account'],
    ['givenUnparsableUrl_whenRedacted_thenNotShown', 'not a url ?code=secret', '[a URL that does not parse]'],
  ];
  for (const [name, url, expected] of cases) {
    test(name, () => {
      // Given / When / Then
      assert.equal(redactedUrl(url), expected);
    });
  }
});
