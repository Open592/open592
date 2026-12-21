import { describe, expect, it } from "vitest";

import { GAME_TICK_MS, TickClock } from "../src/engine/tickClock.ts";

describe("TickClock", () => {
  it("advances monotonically from zero", () => {
    const clock = new TickClock();
    expect(GAME_TICK_MS).toBe(600);
    expect(clock.tick).toBe(0);
    expect(clock.advance()).toBe(1);
    expect(clock.advance()).toBe(2);
    expect(clock.tick).toBe(2);
  });
});
