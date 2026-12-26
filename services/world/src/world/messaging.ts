import { MESSAGE_KIND, formatConsoleColumns } from "@open592/protocol";
import type { MessageKind, ServerPacket } from "@open592/protocol";

import { buildChunkedMessages, buildConsoleMessages } from "./packets.ts";

/** Transport-agnostic sink for developer console output (in-game {@code ClientConsole} or future WebSocket console). */
export interface ConsoleOutput {
  /** Emits one or more plain lines into the console (splitting on newlines and wrapping safely). */
  print(text: string): void;
  /** Emits a single columnar row formatted with {@code \b} ({@code 0x08}) delimiters for {@code ClientConsole.draw}. */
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
  /** Sends a typed {@code MESSAGE_GAME} (opcode 26) notice with optional sender name. */
  sendTyped(kind: MessageKind, text: string, sender?: string): void;
  /** Developer console output view backed by {@code MESSAGE_GAME} kind 99. */
  readonly console: ConsoleOutput;
}

/** Creates a {@link PlayerMessenger} emitting framed {@code MESSAGE_GAME} (opcode 26) packets via {@code sendMany}. */
export function createPlayerMessenger(
  sendMany: (packets: readonly ServerPacket[]) => void,
): PlayerMessenger {
  const consoleOutput: ConsoleOutput = {
    print(text: string): void {
      sendMany(buildConsoleMessages(text));
    },
    columns(cells: readonly string[]): void {
      sendMany(buildConsoleMessages(formatConsoleColumns(cells)));
    },
    table(headers: readonly string[], rows: readonly (readonly string[])[]): void {
      const packets: ServerPacket[] = [];
      if (headers.length > 0) {
        packets.push(...buildConsoleMessages(formatConsoleColumns(headers)));
      }
      for (const row of rows) {
        packets.push(...buildConsoleMessages(formatConsoleColumns(row)));
      }
      sendMany(packets);
    },
    error(text: string): void {
      sendMany(buildConsoleMessages(`Error: ${text}`));
    },
  };

  return {
    sendGame(text: string): void {
      sendMany(buildChunkedMessages(text, MESSAGE_KIND.GAME));
    },
    sendTyped(kind: MessageKind, text: string, sender = ""): void {
      sendMany(buildChunkedMessages(text, kind, sender));
    },
    console: consoleOutput,
  };
}
