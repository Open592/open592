/** Execution priority semantics matching Jagex RuneScript and Void action queues. */
export type QueuePriority = "weak" | "normal" | "strong" | "soft" | "long";

/** Suspension token yielded by a synchronous {@link PlayerAction} generator. */
export type ActionYield =
  | {
      /** Pause execution for {@link ticks} deterministic 600ms game ticks. */
      readonly kind: "delay";
      /** Positive number of 600ms ticks to suspend before resuming. */
      readonly ticks: number;
    }
  | {
      /** Pause execution until {@link predicate} evaluates to true on a subsequent tick. */
      readonly kind: "wait_until";
      /** Condition polled once per tick before resuming the generator. */
      readonly predicate: () => boolean;
    };

/** Suspends the active generator action for {@code ticks} deterministic 600ms game cycles. */
export function delay(ticks: number): ActionYield {
  return { kind: "delay", ticks: Math.max(1, Math.trunc(ticks)) };
}

/** Suspends the active generator action until {@code predicate} returns true on a tick. */
export function waitUntil(predicate: () => boolean): ActionYield {
  return { kind: "wait_until", predicate };
}

/** Synchronous tick-stepped player action generator yielding {@link ActionYield} instructions. */
export type PlayerAction = Generator<ActionYield, void, void>;

/** Factory producing a fresh {@link PlayerAction} generator when an action starts. */
export type PlayerActionFactory = () => PlayerAction;

interface QueuedEntry {
  readonly name: string;
  readonly priority: QueuePriority;
  readonly factory: PlayerActionFactory;
  generator: PlayerAction | undefined;
  remainingTicks: number;
  waitPredicate: (() => boolean) | undefined;
  done: boolean;
}

/** Host callbacks enabling {@link ActionQueue} to check modal state and close interfaces on strong actions. */
export interface ActionQueueHost {
  /** Returns true while a blocking modal interface or dialogue is open on the player. */
  readonly hasModalOpen: boolean;
  /** Closes active blocking modal interfaces when a {@code strong} action preempts. */
  closeInterfaces(): void;
  /** Optional error sink invoked if a generator action throws an uncaught error. */
  onActionError?(name: string, error: unknown): void;
}

/** Deterministic synchronous per-player generator queue implementing weak, normal, strong, soft, and long semantics. */
export class ActionQueue {
  readonly #host: ActionQueueHost;
  readonly #entries: QueuedEntry[] = [];

  /** Creates an action queue bound to {@code host}. */
  constructor(host: ActionQueueHost) {
    this.#host = host;
  }

  /** Number of pending or suspended actions currently in the queue. */
  get size(): number {
    return this.#entries.length;
  }

  /** True when at least one {@code strong} action is pending or actively suspended (locks player movement). */
  get isMovementLocked(): boolean {
    return this.hasPriority("strong");
  }

  /** Returns true when any active or pending action matches {@code priority}. */
  hasPriority(priority: QueuePriority): boolean {
    return this.#entries.some((entry) => !entry.done && entry.priority === priority);
  }

  /** Returns true when any active or pending action has {@code name}. */
  contains(name: string): boolean {
    return this.#entries.some((entry) => !entry.done && entry.name === name);
  }

  /** Enqueues a generator action with explicit {@code priority} and optional {@code initialDelay} ticks. */
  enqueue(
    name: string,
    priority: QueuePriority,
    factory: PlayerActionFactory,
    initialDelay = 0,
  ): boolean {
    if (priority === "strong") {
      this.#host.closeInterfaces();
      this.clearWeak();
    }
    this.#entries.push({
      name,
      priority,
      factory,
      generator: undefined,
      remainingTicks: Math.max(0, Math.trunc(initialDelay)),
      waitPredicate: undefined,
      done: false,
    });
    return true;
  }

  /** Enqueues an interruptible {@code weak} action (cleared on movement, interactions, or strong actions). */
  weak(name: string, factory: PlayerActionFactory, initialDelay = 0): boolean {
    return this.enqueue(name, "weak", factory, initialDelay);
  }

  /** Enqueues a {@code normal} action that waits while modal interfaces are open. */
  normal(name: string, factory: PlayerActionFactory, initialDelay = 0): boolean {
    return this.enqueue(name, "normal", factory, initialDelay);
  }

  /** Enqueues a non-interruptible {@code strong} action that closes modals, clears weak actions, and locks movement. */
  strong(name: string, factory: PlayerActionFactory, initialDelay = 0): boolean {
    return this.enqueue(name, "strong", factory, initialDelay);
  }

  /** Enqueues a {@code soft} background action that runs even while busy or modal-open without locking movement. */
  soft(name: string, factory: PlayerActionFactory, initialDelay = 0): boolean {
    return this.enqueue(name, "soft", factory, initialDelay);
  }

  /** Enqueues a {@code long} action that fast-forwards to completion on logout rather than cancelling. */
  long(name: string, factory: PlayerActionFactory, initialDelay = 0): boolean {
    return this.enqueue(name, "long", factory, initialDelay);
  }

  /** Cancels and disposes all {@code weak} actions (running any {@code finally} cleanup blocks). */
  clearWeak(): void {
    this.clearByPriority("weak");
  }

  /** Cancels and disposes all actions matching {@code priority}. */
  clearByPriority(priority: QueuePriority): void {
    for (let i = this.#entries.length - 1; i >= 0; i -= 1) {
      const entry = this.#entries[i];
      if (entry !== undefined && entry.priority === priority) {
        this.#dispose(entry);
        this.#entries.splice(i, 1);
      }
    }
  }

  /** Cancels and disposes all actions matching {@code name}, returning true if any were removed. */
  clearByName(name: string): boolean {
    let removed = false;
    for (let i = this.#entries.length - 1; i >= 0; i -= 1) {
      const entry = this.#entries[i];
      if (entry !== undefined && entry.name === name) {
        this.#dispose(entry);
        this.#entries.splice(i, 1);
        removed = true;
      }
    }
    return removed;
  }

  /** Cancels and disposes every action in the queue. */
  clearAll(): void {
    for (const entry of this.#entries) {
      this.#dispose(entry);
    }
    this.#entries.length = 0;
  }

  /** Fast-forwards all {@code long} actions to completion during logout, then discards remaining actions. */
  fastForwardOnLogout(maxStepsPerAction = 64): void {
    const longs = this.#entries.filter((entry) => !entry.done && entry.priority === "long");
    for (const entry of longs) {
      let steps = 0;
      while (!entry.done && steps < maxStepsPerAction) {
        entry.remainingTicks = 0;
        entry.waitPredicate = undefined;
        this.#stepEntry(entry);
        steps += 1;
      }
    }
    this.clearAll();
  }

  /** Advances queued actions by one deterministic 600ms tick; returns true if movement is locked this tick. */
  tick(): boolean {
    if (this.#entries.length === 0) {
      return false;
    }
    let lockedThisTick = this.hasPriority("strong");
    if (lockedThisTick) {
      this.#host.closeInterfaces();
      this.clearWeak();
    }

    const snapshot = [...this.#entries];
    for (const entry of snapshot) {
      if (entry.done) {
        continue;
      }
      if (entry.priority !== "soft" && entry.priority !== "strong" && this.#host.hasModalOpen) {
        continue;
      }
      if (entry.priority !== "soft" && entry.priority !== "strong" && this.hasPriority("strong")) {
        continue;
      }
      if (entry.remainingTicks > 0) {
        entry.remainingTicks -= 1;
        if (entry.remainingTicks > 0) {
          continue;
        }
      }
      if (entry.waitPredicate !== undefined) {
        if (!entry.waitPredicate()) {
          continue;
        }
        entry.waitPredicate = undefined;
      }
      this.#stepEntry(entry);
      if (entry.priority === "strong") {
        lockedThisTick = true;
      }
    }

    for (let i = this.#entries.length - 1; i >= 0; i -= 1) {
      if (this.#entries[i]?.done === true) {
        this.#entries.splice(i, 1);
      }
    }

    return lockedThisTick || this.hasPriority("strong");
  }

  #stepEntry(entry: QueuedEntry): void {
    try {
      entry.generator ??= entry.factory();
      const result = entry.generator.next();
      if (result.done === true) {
        entry.done = true;
        return;
      }
      const yielded = result.value;
      if (yielded.kind === "delay") {
        entry.remainingTicks = yielded.ticks;
      } else {
        entry.waitPredicate = yielded.predicate;
      }
    } catch (error) {
      entry.done = true;
      this.#host.onActionError?.(entry.name, error);
    }
  }

  #dispose(entry: QueuedEntry): void {
    entry.done = true;
    try {
      entry.generator?.return();
    } catch (error) {
      this.#host.onActionError?.(entry.name, error);
    }
    entry.generator = undefined;
  }
}
