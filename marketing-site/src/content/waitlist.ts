// Copy of the waitlist form and its utility pages: /waitlist/check-email, /confirm and /manage (MW.4,
// plan 6.4). Statements about the beta, access or joining are programme statements (ProgrammeText);
// the consent text and the statement of the required box come from legal/notices.json, versioned and hashed (PRIV-1);
// everything else is a statement about this site (`site`) or an interface label (`ui`). Every state a
// script shows is rendered in the page (hidden until used), so the copy gates see it.
import { readFileSync } from 'node:fs';
import path from 'node:path';
import { countryNames, listedCountryRules, parseCountryRules } from '../config/waitlist-countries.ts';
import { listedWaitlistEnd, parseWaitlistEnd, utcTime } from '../config/waitlist-end.ts';
import { programme, site, ui } from './copy.ts';

interface TextRegistry {
  currentNotice: string;
  currentForm: string;
  notices: { version: string; consentFile: string }[];
  forms: { version: string; statementFile?: string }[];
}

const LEGAL = path.resolve(process.cwd(), 'legal');
const registry = JSON.parse(readFileSync(path.join(LEGAL, 'notices.json'), 'utf8')) as TextRegistry;
const read = (file: string): string => readFileSync(path.join(LEGAL, file), 'utf8').replace(/\n$/, '');

/**
 * The current consent text and the statement of the form's required box, with their versions;
 * scripts/gen-waitlist-legal.ts checks that the built page shows exactly them.
 */
export const consent = {
  noticeVersion: registry.currentNotice,
  formVersion: registry.currentForm,
  paragraphs: read(registry.notices.find((entry) => entry.version === registry.currentNotice)!.consentFile).split('\n\n'),
  statement: read(registry.forms.find((entry) => entry.version === registry.currentForm)!.statementFile!),
};

/** The list the Worker checks (src/config/waitlist-countries.json); a broken one stops the build here. */
const { countries } = parseCountryRules(listedCountryRules);

/** Who the form is for. Placeholder wording, like the consent text, until the maintainer accepts the final texts (MW.8). */
export const eligibility = {
  codes: countries,
  who: site(`This form is for people who are 18 or older and in one of these countries or regions: ${new Intl.ListFormat('en-GB').format(countryNames(countries))}.`),
  check: site('When you send the form, we look once at the country your connection comes from, and we do not keep it. You may be refused if you use a VPN or travel.'),
};

/** The end dates the Worker follows (src/config/waitlist-end.json); broken ones stop the build here. */
const end = parseWaitlistEnd(listedWaitlistEnd);

/** The end of the waitlist on the form's page; null while no dates are set, which production refuses. */
export const closing = end === null ? null : {
  at: end.signUpsEnd,
  dates: site(`This form closes on ${end.lastSignUpDay} at ${utcTime(end.signUpsEnd)}. We delete every entry by ${end.lastStorageDay}; the history of our database ends 7 days later.`),
  title: ui('Waitlist closed'),
  closed: site(`This form closed on ${end.lastSignUpDay}, and we send no more emails. We delete every entry by ${end.lastStorageDay}; the history of our database ends 7 days later.`),
  links: site('You can still unsubscribe or delete your data with the links in our emails.'),
};

/** Shared states of the form and the pages. */
export const states = {
  errorTitle: ui('There is a problem'),
  emailMissing: site('Enter your email address.'),
  emailInvalid: site('Enter a complete email address.'),
  statementMissing: site('Tick the box about your age and your country.'),
  challengeLoad: site('Our spam check could not load. Check that your browser allows challenges.cloudflare.com, then try again.'),
  challengePending: site('The spam check is still running. Try again in a moment.'),
  challengeFailed: site('We could not verify the request. Please try again.'),
  countryNotOpen: site('Your connection seems to come from a country that is not on our list, so we did not store your address. If you are in a listed country and use a VPN, turn it off and try again.'),
  countryUnknown: site('We could not tell which country your connection comes from, so we did not store your address. If you use a VPN or Tor, turn it off and try again.'),
  rateLimited: site('Too many attempts from your network. Please wait a minute and try again.'),
  maintenance: site('We are doing maintenance. Please try again shortly.'),
  unavailable: site('Something went wrong on our side. Please try again in a minute.'),
  network: site('The request did not reach us. Check your connection and try again.'),
  noScript: site('This page needs JavaScript. To make a request by email instead, see the privacy page.'),
  privacyLink: ui('Privacy notice'),
  termsLink: ui('Terms of use'),
  sending: ui('Sending…'),
};

export const form = {
  consentLabel: ui('How we use your address'),
  noScript: site('This form needs JavaScript. To make a request by email instead, see the privacy page.'),
  challenge: site('This form loads a spam check from challenges.cloudflare.com. It looks at your IP address and your browser.'),
  honeypot: ui('Leave this field empty'),
};

export const checkEmail = {
  meta: site('Check your inbox for the confirmation link.'),
  title: ui('Check your inbox'),
  heading: site('Check your inbox.'),
  sent: site('We sent a confirmation link to the address you entered. Open it to confirm your address.'),
  delayed: site('Confirmation emails can take longer than usual to arrive.'),
  newest: site('If you get more than one of these emails, use the newest one.'),
  later: site('If nothing arrives in 15 minutes, send the form again.'),
  noAccess: programme('no-access'),
};

export const confirmPage = {
  meta: site('Confirm your email address.'),
  title: ui('Confirm your email'),
  heading: ui('Confirm your email address'),
  intro: site('Press the button to confirm your email address.'),
  button: ui('Confirm my email'),
  noToken: site('This page opens from the link in the confirmation email.'),
  confirmed: site('Your email address is confirmed.'),
  already: site('You are already confirmed.'),
  expired: site('This link has expired.'),
  invalid: site('This link is not valid.'),
  again: programme('cta-waitlist'),
  noAccess: programme('no-access'),
  questions: {
    title: ui('Three optional questions'),
    intro: site('The answers are optional and help us plan. You can answer them within the next hour.'),
    useCase: { label: ui('What would you use it for?'), options: [
      { value: 'add_outgoing_webhooks', label: ui('Add outgoing webhooks to a product') },
      { value: 'replace_in_house', label: ui('Replace an in-house webhook system') },
      { value: 'notify_partners', label: ui('Notify customers of events') },
      { value: 'exploring', label: ui('Just exploring') },
    ] },
    monthlyVolume: { label: ui('How many webhooks a month?'), options: [
      { value: 'not_live', label: ui('Not live yet') },
      { value: 'lt_100k', label: ui('Fewer than 100,000') },
      { value: '100k_1m', label: ui('100,000 to 1 million') },
      { value: '1m_10m', label: ui('1 to 10 million') },
      { value: 'gt_10m', label: ui('More than 10 million') },
    ] },
    receiverRegion: { label: ui('Where are most of the receivers?'), options: [
      { value: 'india', label: ui('India') },
      { value: 'asia_other', label: ui('Elsewhere in Asia') },
      { value: 'europe', label: ui('Europe') },
      { value: 'north_america', label: ui('North America') },
      { value: 'mixed', label: ui('Several regions') },
      { value: 'unknown', label: ui('Not sure') },
    ] },
    none: ui('No answer'),
    partner: ui('Design-partner interest'),
    save: ui('Save answers'),
    saved: site('Thank you. The answers are saved.'),
    expired: site('The answers can no longer be saved: the link for them was valid for one hour.'),
  },
};

export const managePage = {
  meta: site('Unsubscribe or delete your data.'),
  title: ui('Manage your email'),
  heading: ui('Manage your email'),
  intro: site('Unsubscribe from these emails, take back one choice, or delete your data.'),
  noToken: site('This page opens from the link in our emails.'),
  unsubscribe: ui('Unsubscribe'),
  unsubscribeAsk: site('Stop every email to this address? We then delete your entry within about two days.'),
  unsubscribeYes: ui('Yes, unsubscribe'),
  partner: ui('Stop design-partner contact'),
  partnerAsk: site('Take back this choice and delete your answers to the three optional questions? Nothing else changes.'),
  partnerYes: ui('Yes, stop it'),
  erase: ui('Delete my data'),
  eraseAsk: site('Delete your entry and everything linked to it? This cannot be undone. A coded record without your address stays for up to about 16 days, so that a repair of our database cannot bring you back.'),
  eraseYes: ui('Yes, delete my data'),
  cancel: ui('Cancel'),
  // The periods are the configuration's (worker/test/unsubscribed-retention.test.ts).
  unsubscribed: site('You are unsubscribed. We delete your entry within about two days.'),
  gone: site('This entry is deleted already and gets no email. If you came back later, use the link in our newest email.'),
  partnerDone: site('Your choice is taken back and your optional answers are deleted. Nothing else changed.'),
  erased: site('Your entry is deleted.'),
  /** Beside both answers: what stays, and for how long. */
  traces: site('For 7 more days the history of our database holds it, with your address encrypted. A coded record without your address is gone in up to about 16 days. If our emails bounced or were reported as spam, a coded “do not email” record stays for up to about a year.'),
  invalid: site('This link is not valid. It may come from an older email.'),
};
