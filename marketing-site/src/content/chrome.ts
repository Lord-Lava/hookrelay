// The copy of the page frame: header, menu, theme control, footer and the shared calls to action.
import { brand, navigation } from '../config/site.ts';
import { positioning, programme, site, ui } from './copy.ts';

export const chrome = {
  skip: ui('Skip to content'),
  wordmark: ui(brand.wordmark),
  primaryNav: ui('Primary'),
  nav: navigation.map((item) => ui(item.label)),
  menu: ui('Menu'),
  legend: ui('Legend'),
  closeMenu: ui('Close menu'),
  theme: {
    group: ui('Colour theme'),
    label: ui('Theme'),
    dark: ui('Dark'),
    light: ui('Light'),
    system: ui('System'),
  },
  cta: programme('cta-waitlist'),
  secondaryCta: ui('Explore the playground'),
  footer: {
    tagline: positioning('Outbound webhook infrastructure for B2B software teams.', 'subscription-fanout', 'attempt-resigned'),
    access: programme('access-line'),
    groups: {
      product: ui('Product'),
      waitlist: ui('Waitlist'),
      legal: ui('Legal'),
    },
    links: {
      howItWorks: ui('How it works'),
      playground: ui('Playground'),
      security: ui('Security'),
      earlyAccess: programme('cta-waitlist'),
      designPartners: ui('Design partners'),
      faq: ui('FAQ'),
      privacy: ui('Privacy'),
      terms: ui('Terms'),
      notices: ui('Third-party notices'),
    },
    provisional: site('The product name and mark are provisional.'),
    /** The banner of every page of a preview deployment (MW-D23); never in another build. */
    previewBanner: site('Preview: working name, not for distribution'),
    figures: site('Figures on this site illustrate documented behaviour; they are not product screens.'),
  },
  copy: {
    button: ui('Copy'),
    copied: ui('Copied to clipboard.'),
    failed: ui('Copy failed. Select the text and copy it with your keyboard.'),
  },
  scrollHint: ui('Scroll sideways for long lines'),
  /** The page-level motion control (src/scripts/motion.ts). */
  motion: {
    pause: ui('Pause animations'),
    label: ui('Animations'),
  },
  /** Step, attempt and chapter numerals drawn in figures and markers. */
  numerals: ['1', '2', '3', '4', '5', '6', '7', '8', '9', '10', '11', '12'].map(ui),
  /** The names of the synthetic endpoints in figures and the simulator. */
  endpoints: ['A', 'B', 'C'].map(ui),
};
