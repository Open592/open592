import { describe, expect, it } from "vitest";

import {
  CLIENT_OPCODES,
  CONSOLE_COLUMN_SEPARATOR,
  MESSAGE_KIND,
  PacketBuffer,
  PLAYER_MOD_LEVEL,
  SERVER_OPCODES,
  STAFF_RIGHTS,
  chunkMessageText,
  createPlayerPrivileges,
  decodeClientCheat,
  encodeCp1252,
  formatConsoleColumns,
  normalizeStaffRights,
} from "../src/index.ts";

describe("Developer tools protocol primitives", () => {
  it("exposes authentic rev-592 opcodes and message kinds", () => {
    expect(CLIENT_OPCODES.CLIENT_CHEAT).toBe(78);
    expect(SERVER_OPCODES.SYNTH_SOUND).toBe(19);
    expect(SERVER_OPCODES.DEBUG_SERVER_TRIGGERS).toBe(88);
    expect(MESSAGE_KIND.GAME).toBe(0);
    expect(MESSAGE_KIND.CONSOLE).toBe(99);
  });

  it("evaluates staff rights and CS2 playerModLevel mute thresholds accurately", () => {
    const player = createPlayerPrivileges(0, 0);
    expect(player.hasRights(STAFF_RIGHTS.PLAYER)).toBe(true);
    expect(player.hasRights(STAFF_RIGHTS.PLAYER_MOD)).toBe(false);
    expect(player.isPlayerMod()).toBe(false);
    expect(player.isJagexMod()).toBe(false);
    expect(player.canSuggestMute()).toBe(false);
    expect(player.canDirectMute()).toBe(false);

    const juniorPmod = createPlayerPrivileges(1, PLAYER_MOD_LEVEL.SUGGEST_MUTE_MIN);
    expect(juniorPmod.isPlayerMod()).toBe(true);
    expect(juniorPmod.isJagexMod()).toBe(false);
    expect(juniorPmod.canSuggestMute()).toBe(true);
    expect(juniorPmod.canDirectMute()).toBe(false);

    const seniorPmod = createPlayerPrivileges(1, PLAYER_MOD_LEVEL.DIRECT_MUTE_MIN);
    expect(seniorPmod.canSuggestMute()).toBe(true);
    expect(seniorPmod.canDirectMute()).toBe(true);

    const jmod = createPlayerPrivileges(2, 0);
    expect(jmod.hasRights(STAFF_RIGHTS.JAGEX_MOD)).toBe(true);
    expect(jmod.isPlayerMod()).toBe(true);
    expect(jmod.isJagexMod()).toBe(true);
    expect(jmod.canSuggestMute()).toBe(true);
    expect(jmod.canDirectMute()).toBe(true);

    expect(normalizeStaffRights(-1)).toBe(STAFF_RIGHTS.PLAYER);
    expect(normalizeStaffRights(99)).toBe(STAFF_RIGHTS.JAGEX_MOD);
  });

  it("decodes raw CLIENT_CHEAT wire payloads", () => {
    const typedBody = new PacketBuffer().p1(0).pjstr("  Tele  Varrock   tablet ").toUint8Array();
    expect(decodeClientCheat(typedBody)).toEqual({
      fromShortcut: false,
      raw: "  Tele  Varrock   tablet ",
    });

    const shortcutBody = new PacketBuffer().p1(1).pjstr("tele 0,50,50,22,18").toUint8Array();
    expect(decodeClientCheat(shortcutBody)).toEqual({
      fromShortcut: true,
      raw: "tele 0,50,50,22,18",
    });
  });

  it("formats console columns with backspace delimiters and chunks lines safely within varbyte limits", () => {
    expect(formatConsoleColumns(["tele", "tele <loc>", "Jump to tile"])).toBe(
      `tele${CONSOLE_COLUMN_SEPARATOR}tele <loc>${CONSOLE_COLUMN_SEPARATOR}Jump to tile`,
    );

    const longLine = "word ".repeat(80).trim();
    const chunks = chunkMessageText(`line1\r\n${longLine}\nline3`, 80);
    expect(chunks[0]).toBe("line1");
    expect(chunks.at(-1)).toBe("line3");
    for (const chunk of chunks) {
      expect(encodeCp1252(chunk).length).toBeLessThanOrEqual(80);
    }
  });
});
