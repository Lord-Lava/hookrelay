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
  /** The most UTF-8 bytes of event data the playground's editor takes (far below the API's limit). */
  playgroundMaxDataBytes: 16_384,
  /** The deepest nesting of event data the playground runs (far below what the API's JSON reader takes). */
  playgroundMaxNesting: 32,
  /** How long after the inspected moment an action you take in the playground happens. */
  actionDelaySeconds: 1,
  /** How long after a dead letter a scripted "you replay" request comes in the playground's scenarios. */
  replayAfterSeconds: 600,
  /** How long before the end of the replay window the late replay of the playground's horizon scenario comes. */
  lateReplayLeadSeconds: 3600,
  /** The Unix time at which every simulation starts (synthetic; 2026-01-01T00:00:00Z). */
  epochSeconds: 1_767_225_600,
} as const;
