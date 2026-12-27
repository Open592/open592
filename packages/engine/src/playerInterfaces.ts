import type { ActionQueueHost } from "./actionQueue.ts";
import type { PlayerEffect } from "./playerEvents.ts";
import type { SymbolRef, SymbolRegistry } from "./symbols.ts";

/** Transport-free modal interface, CS2 script, and server-trigger controller owned by a {@link Player}. */
export class PlayerInterfaces implements ActionQueueHost {
  readonly #symbols: SymbolRegistry;
  readonly #emit: (effect: PlayerEffect) => void;
  #hasModalOpen = false;

  /** Creates an interface controller backed by {@code symbols} and an effect sink. */
  constructor(symbols: SymbolRegistry, emit: (effect: PlayerEffect) => void) {
    this.#symbols = symbols;
    this.#emit = emit;
  }

  /** True while a blocking modal interface is open on the owning player. */
  get hasModalOpen(): boolean {
    return this.#hasModalOpen;
  }

  /** Opens an Archive 3 interface in the primary sub-interface slot (marking modal state when {@code modal}). */
  open(id: SymbolRef, modal = true): void {
    const interfaceId = this.#symbols.resolve("interface", id);
    if (modal) {
      this.#hasModalOpen = true;
    }
    this.#emit({ kind: "if_open_sub", interfaceId, modal });
  }

  /** Closes the primary modal interface slot when open (or unconditionally when {@code forceEmit} is true). */
  close(forceEmit = false): void {
    if (this.#hasModalOpen || forceEmit) {
      this.#hasModalOpen = false;
      this.#emit({ kind: "if_close_modal" });
    }
  }

  /** {@link ActionQueueHost} hook invoked when a {@code strong} action preempts open modal interfaces. */
  closeInterfaces(): void {
    this.close(false);
  }

  /** Schedules a CS2 client script invocation ({@code RUNCLIENTSCRIPT}). */
  runClientScript(scriptId: number, args: readonly (number | string)[] = []): void {
    this.#emit({ kind: "run_cs2", scriptId, args });
  }

  /** Sends a WIP {@code DEBUG_SERVER_TRIGGERS} component trigger bitmask. */
  sendDebugTriggers(interfaceId: number, startComp: number, endComp: number, mask: number): void {
    this.#emit({ kind: "debug_triggers", interfaceId, startComp, endComp, mask });
  }
}
