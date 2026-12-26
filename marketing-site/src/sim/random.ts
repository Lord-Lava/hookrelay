// Seeded randomness for the simulation engine (plan 10.1): sfc32, a small 128-bit generator with a
// published reference, seeded from one 32-bit integer through splitmix32 so neighbouring seeds give
// unrelated sequences. No Math.random: the same seed always gives the same simulation.

export interface Random {
  /** A float in [0, 1). */
  next(): number;
  /** A whole number drawn uniformly from [low, high], both included. */
  integer(low: number, high: number): number;
}

function splitmix32(seed: number): () => number {
  let state = seed >>> 0;
  return () => {
    state = (state + 0x9e3779b9) >>> 0;
    let z = state;
    z = Math.imul(z ^ (z >>> 16), 0x21f0aaad) >>> 0;
    z = Math.imul(z ^ (z >>> 15), 0x735a2d97) >>> 0;
    return (z ^ (z >>> 15)) >>> 0;
  };
}

export function sfc32(seed: number): Random {
  const init = splitmix32(seed);
  let a = init();
  let b = init();
  let c = init();
  let d = init();
  const raw = (): number => {
    const t = (((a + b) >>> 0) + d) >>> 0;
    d = (d + 1) >>> 0;
    a = b ^ (b >>> 9);
    b = (c + (c << 3)) >>> 0;
    c = ((c << 21) | (c >>> 11)) >>> 0;
    c = (c + t) >>> 0;
    return t;
  };
  // Discard the first outputs, as the reference implementation recommends.
  for (let index = 0; index < 12; index += 1) raw();
  return {
    next: () => raw() / 4294967296,
    integer(low: number, high: number): number {
      if (!Number.isInteger(low) || !Number.isInteger(high) || high < low) throw new Error(`random: bad range [${low}, ${high}]`);
      return low + Math.floor((raw() / 4294967296) * (high - low + 1));
    },
  };
}
