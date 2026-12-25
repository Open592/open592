/** Tick duration in milliseconds matching revision 592 game cycles. */
export const GAME_TICK_MS = 600;

/** Deterministic tick counter advancing one 600ms game cycle per step. */
export class TickClock {
  #currentTick = 0;

  /** Returns the current monotonic game tick index. */
  get tick(): number {
    return this.#currentTick;
  }

  /** Advances the game clock by one deterministic tick and returns the new tick index. */
  advance(): number {
    this.#currentTick += 1;
    return this.#currentTick;
  }
}
