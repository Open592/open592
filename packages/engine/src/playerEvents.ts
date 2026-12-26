import { MESSAGE_KIND, formatConsoleColumns } from "@open592/protocol";
import type { MessageKind } from "@open592/protocol";

import type { Coord } from "./coord.ts";

/** Transport-agnostic outbound intent emitted by a domain {@link Player} for its attached session. */
export type PlayerEffect =
  | {
      readonly kind: "message";
      readonly messageKind: MessageKind;
      readonly text: string;
      readonly sender: string;
    }
  | {
      readonly kind: "stat";
      readonly skillId: number;
      readonly level: number;
      readonly experience: number;
    }
  | { readonly kind: "varp"; readonly id: number; readonly value: number }
  | { readonly kind: "varbit"; readonly id: number; readonly value: number }
  | { readonly kind: "varc"; readonly id: number; readonly value: number }
  | { readonly kind: "run_energy"; readonly energy: number }
  | {
      readonly kind: "sound";
      readonly id: number;
      readonly loops: number;
      readonly delayCycles: number;
      readonly volume: number;
    }
  | { readonly kind: "minimap_flag"; readonly coord: Coord | undefined }
  | { readonly kind: "rebuild_scene" }
  | { readonly kind: "if_open_sub"; readonly interfaceId: number; readonly modal: boolean }
  | { readonly kind: "if_close_modal" }
  | {
      readonly kind: "run_cs2";
      readonly scriptId: number;
      readonly args: readonly (number | string)[];
    }
  | {
      readonly kind: "debug_triggers";
      readonly interfaceId: number;
      readonly startComp: number;
      readonly endComp: number;
      readonly mask: number;
    }
  | { readonly kind: "reboot_timer"; readonly ticks: number }
  | { readonly kind: "logout" };

/** Transport-agnostic sink for developer console output (in-game {@code ClientConsole} or remote console). */
export interface ConsoleOutput {
  /** Emits one or more plain lines into the console. */
  print(text: string): void;
  /** Emits a single columnar row formatted with {@code \b} ({@code 0x08}) delimiters. */
  columns(cells: readonly string[]): void;
  /** Emits a header row followed by aligned columnar data rows. */
  table(headers: readonly string[], rows: readonly (readonly string[])[]): void;
  /** Emits an error diagnostic line into the console. */
  error(text: string): void;
}

/** Unified outbound messaging facade for player chatbox notices and developer console lines. */
export interface PlayerMessenger {
  /** Sends one or more standard chatbox game lines ({@code MESSAGE_GAME} kind 0). */
  sendGame(text: string): void;
  /** Sends a typed {@code MESSAGE_GAME} notice with optional sender name. */
  sendTyped(kind: MessageKind, text: string, sender?: string): void;
  /** Developer console output view backed by {@code MESSAGE_GAME} kind 99. */
  readonly console: ConsoleOutput;
}

/** Creates a transport-agnostic {@link PlayerMessenger} that emits {@code "message"} {@link PlayerEffect}s. */
export function createEffectPlayerMessenger(emit: (effect: PlayerEffect) => void): PlayerMessenger {
  const emitConsole = (text: string): void => {
    emit({ kind: "message", messageKind: MESSAGE_KIND.CONSOLE, text, sender: "" });
  };
  const consoleOutput: ConsoleOutput = {
    print(text: string): void {
      emitConsole(text);
    },
    columns(cells: readonly string[]): void {
      emitConsole(formatConsoleColumns(cells));
    },
    table(headers: readonly string[], rows: readonly (readonly string[])[]): void {
      if (headers.length > 0) {
        emitConsole(formatConsoleColumns(headers));
      }
      for (const row of rows) {
        emitConsole(formatConsoleColumns(row));
      }
    },
    error(text: string): void {
      emitConsole(`Error: ${text}`);
    },
  };

  return {
    sendGame(text: string): void {
      emit({ kind: "message", messageKind: MESSAGE_KIND.GAME, text, sender: "" });
    },
    sendTyped(kind: MessageKind, text: string, sender = ""): void {
      emit({ kind: "message", messageKind: kind, text, sender });
    },
    console: consoleOutput,
  };
}
