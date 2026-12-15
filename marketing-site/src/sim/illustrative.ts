// The only numbers of the simulation that are not product policy: the illustrative latencies of a
// synthetic run (plan 10.2: "durations are fixed, labelled illustrative"). They never appear as
// facts on the site, are not claimed anywhere, and change nothing the contract decides (which
// outcome an attempt has, when a retry is due, when a cycle ends).
export const illustrative = {
  /** Validating and committing the event and its publish intent. */
  commitSeconds: 0.02,
  /** From the commit to the 202 response. */
  answerSeconds: 0.02,
  /** From the commit to fan-out, which happens later and apart from the request. */
  fanOutSeconds: 0.25,
  /** The largest extra wait before the delivery engine takes a due delivery (drawn per attempt). */
  pickupSeconds: 0.25,
  /** How long a receiver that answers takes to answer. */
  answerDurationSeconds: 0.12,
  /** The Unix time at which every simulation starts (synthetic; 2026-01-01T00:00:00Z). */
  epochSeconds: 1_767_225_600,
} as const;
