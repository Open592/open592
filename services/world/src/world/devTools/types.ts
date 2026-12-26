import type { StaffRights } from "@open592/protocol";

import type { GameSession } from "../gameSession.ts";
import type { ConsoleOutput } from "../messaging.ts";
import type { PlayerEntity } from "../playerAppearance.ts";
import type { Scene } from "../scene.ts";
import type { WorldState } from "../worldState.ts";
import type { DevCommandRegistry } from "./registry.ts";

/** Logical grouping shown by the built-in {@code help} command. */
export type DevCommandCategory = "help" | "navigation" | "diagnostics" | "player";

/** Execution context handed to every registered {@link DevCommand}. */
export interface DevCommandContext {
  /** Invoking player entity with coordinates, privileges, and GPI mask helpers. */
  readonly player: PlayerEntity;
  /** Invoking player session providing teleport, state mutation, and packet helpers. */
  readonly session: GameSession;
  /** Invoking player's active scene window and collision grid. */
  readonly scene: Scene;
  /** Owning world state (optional when invoked in isolated session unit tests). */
  readonly world: WorldState | undefined;
  /** Transport-agnostic developer console output sink. */
  readonly output: ConsoleOutput;
  /** Registry executing this command (used by {@code help}). */
  readonly registry: DevCommandRegistry;
  /** True when the command originated from a JMod modifier shortcut. */
  readonly fromShortcut: boolean;
  /** Original raw command text received from the client. */
  readonly raw: string;
}

/** Declarative server-side developer command registered in {@link DevCommandRegistry}. */
export interface DevCommand {
  /** Canonical lowercased command trigger (must not collide with client {@code startsWith} traps). */
  readonly name: string;
  /** Optional lowercased alias triggers. */
  readonly aliases?: readonly string[];
  /** Display category for {@code help} grouping. */
  readonly category: DevCommandCategory;
  /** Minimum {@link StaffRights} required to execute and view this command. */
  readonly minRights: StaffRights;
  /** Compact argument syntax displayed in {@code help}. */
  readonly usage: string;
  /** One-line description displayed in {@code help}. */
  readonly summary: string;
  /** Executes the command with parsed whitespace-delimited {@code args}. */
  execute(ctx: DevCommandContext, args: readonly string[]): void;
}
