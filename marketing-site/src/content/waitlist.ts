// Copy of the waitlist form and its utility pages: /waitlist/check-email, /confirm and /manage (MW.4,
// plan 6.4). Statements about the beta, access or joining are programme statements (ProgrammeText);
// the consent sentence is the current notice of legal/notices.json, versioned and hashed (PRIV-1);
// everything else is a statement about this site (`site`) or an interface label (`ui`). Every state a
// script shows is rendered in the page (hidden until used), so the copy gates see it.
import { readFileSync } from 'node:fs';
import path from 'node:path';
import { programme, site, ui } from './copy.ts';

interface NoticeRegistry {
  currentNotice: string;
  currentForm: string;
  notices: { version: string; consentFile: string; placeholder: boolean }[];
}

const LEGAL = path.resolve(process.cwd(), 'legal');
const registry = JSON.parse(readFileSync(path.join(LEGAL, 'notices.json'), 'utf8')) as NoticeRegistry;
const notice = registry.notices.find((entry) => entry.version === registry.currentNotice)!;
const sentence = readFileSync(path.join(LEGAL, notice.consentFile), 'utf8').replace(/\n$/, '');

/** The current consent sentence and its versions; scripts/gen-waitlist-legal.ts checks the built page shows exactly it. */
export const consent = {
  noticeVersion: registry.currentNotice,
  formVersion: registry.currentForm,
  placeholder: notice.placeholder,
  sentence,
};

/** Shared states of the form and the pages. */
export const states = {
  errorTitle: ui('There is a problem'),
  emailMissing: site('Enter your email address.'),
  emailInvalid: site('Enter a complete email address.'),
  challengeLoad: site('Our spam check could not load. Check that your browser allows challenges.cloudflare.com, then try again.'),
  challengePending: site('The spam check is still running. Try again in a moment.'),
  challengeFailed: site('We could not verify the request. Please try again.'),
  rateLimited: site('Too many attempts from your network. Please wait a minute and try again.'),
  maintenance: site('We are doing maintenance. Please try again shortly.'),
  unavailable: site('Something went wrong on our side. Please try again in a minute.'),
  network: site('The request did not reach us. Check your connection and try again.'),
  noScript: site('This page needs JavaScript. To make a request by email instead, see the privacy page.'),
  privacyLink: ui('Privacy notice'),
  sending: ui('Sending…'),
};

export const form = {
  consentLabel: ui('How we use your address'),
  noScript: site('This form needs JavaScript. To make a request by email instead, see the privacy page.'),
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
  intro: site('Unsubscribe from these emails, or delete every record of your address.'),
  noToken: site('This page opens from the link in our emails.'),
  unsubscribe: ui('Unsubscribe'),
  unsubscribeAsk: site('Stop every email to this address?'),
  unsubscribeYes: ui('Yes, unsubscribe'),
  erase: ui('Delete my data'),
  eraseAsk: site('Delete every record of this address? This cannot be undone.'),
  eraseYes: ui('Yes, delete my data'),
  cancel: ui('Cancel'),
  unsubscribed: site('You are unsubscribed.'),
  erased: site('Your data is deleted.'),
  invalid: site('This link is not valid. It may come from an older email.'),
};
