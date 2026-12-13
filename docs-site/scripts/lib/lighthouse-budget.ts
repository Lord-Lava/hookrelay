// The Lighthouse budget of docs/DEVELOPER_DOCS_PLAN.md Section 10 (PROPOSED values) as data, and the
// verdict on one Lighthouse result (LHR). Used by scripts/lighthouse.ts; unit-tested with synthetic
// results in test/lighthouse.test.ts. Lighthouse's scores are a regression signal, not WCAG
// evidence (Section 10); the accessibility evidence is the axe suite of e2e/site.spec.ts.

/** Minimum score (0 to 1) of every category, mobile emulation. */
export const MINIMUM_SCORES: Readonly<Record<string, number>> = {
  performance: 0.95,
  accessibility: 0.95,
  'best-practices': 0.95,
  seo: 0.95,
};

/** The byte budget of a first load (the search index, fetched on demand, excluded). */
export const BYTE_BUDGET = {
  totalTransferBytes: 150 * 1024,
  scriptTransferBytes: 40 * 1024,
  imageTransferBytes: 200 * 1024,
  fonts: 0,
} as const;

/**
 * Whether a request of the first load is Pagefind's search index, fetched on demand and not counted:
 * a request to the audited page's own origin under /pagefind/. A request to another origin, or with
 * /pagefind/ elsewhere in its URL, counts; without the requested URL nothing is exempt.
 */
function onDemand(url: string, requestedUrl: string | undefined): boolean {
  if (requestedUrl === undefined) return false;
  try {
    const request = new URL(url);
    return request.origin === new URL(requestedUrl).origin && request.pathname.startsWith('/pagefind/');
  } catch {
    return false;
  }
}

/** The parts of a Lighthouse result that the verdict reads. */
export interface LighthouseResult {
  requestedUrl?: string;
  runtimeError?: { code: string; message: string };
  categories: Record<string, { score: number | null } | undefined>;
  audits: Record<string, { details?: { items?: unknown[] } } | undefined>;
}

interface NetworkRequest {
  url: string;
  transferSize: number;
  resourceType: string;
}

function networkRequests(result: LighthouseResult): NetworkRequest[] | null {
  const items = result.audits['network-requests']?.details?.items;
  if (!Array.isArray(items)) return null;
  return items.filter((item): item is NetworkRequest => typeof item === 'object' && item !== null
    && typeof (item as NetworkRequest).url === 'string' && typeof (item as NetworkRequest).transferSize === 'number');
}

/**
 * The problems of one page's result: a runtime error, a category below its score, a byte budget
 * overrun. `scriptBytes` gives a script's compressed body size (Section 10 budgets compressed
 * JavaScript); without it, or when it knows no size for a URL, Lighthouse's transfer size counts.
 */
export function lighthouseProblems(route: string, result: LighthouseResult,
  scriptBytes: (url: string) => number | null = () => null): string[] {
  const label = `lighthouse: ${route}`;
  if (result.runtimeError) {
    return [`${label}: Lighthouse could not audit the page (${result.runtimeError.code}: ${result.runtimeError.message})`];
  }
  const problems: string[] = [];
  for (const [category, minimum] of Object.entries(MINIMUM_SCORES)) {
    const score = result.categories[category]?.score;
    if (typeof score !== 'number') {
      problems.push(`${label}: no ${category} score`);
    } else if (score < minimum) {
      problems.push(`${label}: ${category} score ${Math.round(score * 100)} is below ${Math.round(minimum * 100)}`);
    }
  }
  const requests = networkRequests(result);
  if (requests === null) {
    problems.push(`${label}: the result has no network-requests audit`);
    return problems;
  }
  const firstLoad = requests.filter((request) => !onDemand(request.url, result.requestedUrl));
  const sum = (entries: NetworkRequest[]) => entries.reduce((total, request) => total + request.transferSize, 0);
  const total = sum(firstLoad);
  const scripts = firstLoad.filter((request) => request.resourceType === 'Script')
    .reduce((bytes, request) => bytes + (scriptBytes(request.url) ?? request.transferSize), 0);
  if (total > BYTE_BUDGET.totalTransferBytes) {
    problems.push(`${label}: ${total} bytes transferred on first load, the budget is ${BYTE_BUDGET.totalTransferBytes}`);
  }
  if (scripts > BYTE_BUDGET.scriptTransferBytes) {
    problems.push(`${label}: ${scripts} bytes of JavaScript transferred, the budget is ${BYTE_BUDGET.scriptTransferBytes}`);
  }
  const fonts = firstLoad.filter((request) => request.resourceType === 'Font');
  if (fonts.length > BYTE_BUDGET.fonts) problems.push(`${label}: ${fonts.length} web fonts loaded, the budget is none`);
  for (const image of firstLoad.filter((request) => request.resourceType === 'Image')) {
    if (image.transferSize > BYTE_BUDGET.imageTransferBytes) {
      problems.push(`${label}: the image ${image.url} has ${image.transferSize} bytes, the budget is ${BYTE_BUDGET.imageTransferBytes}`);
    }
  }
  return problems;
}
