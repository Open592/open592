import { encodeCp1252 } from "./cp1252.ts";

/** Revision-592 {@code ServerProt.MESSAGE_GAME} (opcode 26) message kinds verified from CS2 script 84 and FloType. */
export const MESSAGE_KIND = {
  GAME: 0,
  TRADE_REQUEST: 4,
  FRIEND_STATUS: 5,
  ASSIST_REQUEST: 10,
  CONSOLE: 99,
} as const;

/** Numeric {@code MESSAGE_GAME} kind identifier. */
export type MessageKind = (typeof MESSAGE_KIND)[keyof typeof MESSAGE_KIND];

/** Backspace delimiter split by {@code ClientConsole.draw} into equal-width clipped columns. */
export const CONSOLE_COLUMN_SEPARATOR = "\b";

/** Safe per-packet CP1252 payload budget keeping varbyte {@code MESSAGE_GAME} (26) strictly under 255 bytes. */
export const DEFAULT_MESSAGE_MAX_BYTES = 235;

/** Joins console cells with {@code \b} ({@code 0x08}) for native columnar rendering in {@code ClientConsole.draw}. */
export function formatConsoleColumns(columns: readonly string[]): string {
  return columns.join(CONSOLE_COLUMN_SEPARATOR);
}

function wrapSingleLine(line: string, maxBytes: number): string[] {
  if (encodeCp1252(line).length <= maxBytes) {
    return [line];
  }
  const chunks: string[] = [];
  let start = 0;
  while (start < line.length) {
    let end = Math.min(line.length, start + maxBytes);
    while (end > start + 1 && encodeCp1252(line.slice(start, end)).length > maxBytes) {
      end -= 1;
    }
    if (end < line.length) {
      const space = line.lastIndexOf(" ", end);
      if (space > start) {
        end = space;
      }
    }
    chunks.push(line.slice(start, end));
    start = line.charAt(end) === " " ? end + 1 : end;
  }
  return chunks;
}

/** Splits {@code text} on newlines and wraps any line exceeding {@code maxBytes} CP1252 bytes. */
export function chunkMessageText(
  text: string,
  maxBytes: number = DEFAULT_MESSAGE_MAX_BYTES,
): string[] {
  const limit = Math.max(16, Math.min(240, Math.trunc(maxBytes)));
  const normalized = text.replaceAll("\r\n", "\n").replaceAll("\r", "\n");
  const lines = normalized.split("\n");
  const out: string[] = [];
  for (const line of lines) {
    out.push(...wrapSingleLine(line, limit));
  }
  return out;
}
