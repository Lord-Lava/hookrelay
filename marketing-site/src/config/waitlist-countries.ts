// The countries and regions whose people may sign up for the waitlist, from ./waitlist-countries.json: the
// one source for the form's page, for the build and for the Worker (ADR-042, amendment of step MW.8).
import listed from './waitlist-countries.json' with { type: 'json' };

export interface CountryRules {
  /** ISO 3166-1 alpha-2 codes. */
  countries: readonly string[];
  /** What a sign-up gets when nobody can tell its country. */
  unknownCountry: 'refuse' | 'accept';
}

/** The committed file, unchecked: parseCountryRules checks it wherever it is used. */
export const listedCountryRules: unknown = listed;

/** Every code that ISO 3166-1 assigns (249). A code outside it is a typing mistake, never a country. */
export const ISO_3166_1: ReadonlySet<string> = new Set((
  'AD AE AF AG AI AL AM AO AQ AR AS AT AU AW AX AZ BA BB BD BE BF BG BH BI BJ BL BM BN BO BQ BR BS BT BV BW BY BZ '
  + 'CA CC CD CF CG CH CI CK CL CM CN CO CR CU CV CW CX CY CZ DE DJ DK DM DO DZ EC EE EG EH ER ES ET FI FJ FK FM FO FR '
  + 'GA GB GD GE GF GG GH GI GL GM GN GP GQ GR GS GT GU GW GY HK HM HN HR HT HU ID IE IL IM IN IO IQ IR IS IT JE JM JO JP '
  + 'KE KG KH KI KM KN KP KR KW KY KZ LA LB LC LI LK LR LS LT LU LV LY MA MC MD ME MF MG MH MK ML MM MN MO MP MQ MR MS MT MU MV MW MX MY MZ '
  + 'NA NC NE NF NG NI NL NO NP NR NU NZ OM PA PE PF PG PH PK PL PM PN PR PS PT PW PY QA RE RO RS RU RW '
  + 'SA SB SC SD SE SG SH SI SJ SK SL SM SN SO SR SS ST SV SX SY SZ TC TD TF TG TH TJ TK TL TM TN TO TR TT TV TW TZ '
  + 'UA UG UM US UY UZ VA VC VE VG VI VN VU WF WS YE YT ZA ZM ZW').split(' '));

/** Checks the list; throws an Error that says what is wrong. An empty list is refused: it would open to nobody. */
export function parseCountryRules(value: unknown): CountryRules {
  const fail = (problem: string): never => {
    throw new Error(`waitlist-countries.json: ${problem}`);
  };
  if (typeof value !== 'object' || value === null || Array.isArray(value)) return fail('not an object');
  const { $comment: _comment, countries, unknownCountry, ...rest } = value as Record<string, unknown>;
  if (Object.keys(rest).length > 0) return fail(`unknown field ${Object.keys(rest)[0]}`);
  if (!Array.isArray(countries) || countries.length === 0) return fail('countries must be a list with at least one code');
  for (const code of countries as unknown[]) {
    if (typeof code !== 'string' || !ISO_3166_1.has(code)) return fail(`${JSON.stringify(code)} is not an ISO 3166-1 alpha-2 code`);
  }
  if (new Set(countries).size !== countries.length) return fail('a country is listed twice');
  if (unknownCountry !== 'refuse' && unknownCountry !== 'accept') return fail('unknownCountry must be refuse or accept');
  return { countries: countries as string[], unknownCountry };
}

/** The English names in alphabetical order: the everyday short form where one exists ("Hong Kong"), but never an abbreviation ("US"). */
export function countryNames(countries: readonly string[]): string[] {
  const [long, short] = (['long', 'short'] as const).map((style) => new Intl.DisplayNames(['en'], { type: 'region', style })) as [Intl.DisplayNames, Intl.DisplayNames];
  return countries.map((code) => {
    const brief = short.of(code)!;
    return brief.length > 3 ? brief : long.of(code)!;
  }).sort((a, b) => a.localeCompare(b, 'en'));
}
