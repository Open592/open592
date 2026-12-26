import { describe, expect, it } from "vitest";

import {
  CLIENT_OPCODES,
  CLIENT_PREFIX_TRAPS,
  CONSOLE_COLUMN_SEPARATOR,
  MESSAGE_KIND,
  MODE_WHERE,
  PacketBuffer,
  PLAYER_MOD_LEVEL,
  SERVER_OPCODES,
  STAFF_RIGHTS,
  chunkMessageText,
  createPlayerPrivileges,
  decodeClientCheat,
  defaultRightsForEnvironment,
  encodeCp1252,
  findClientPrefixTrap,
  formatConsoleColumns,
  normalizeStaffRights,
  parseTeleportTarget,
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

  it("defaults auto-created accounts to JMod on LOCAL and WTQA only", () => {
    expect(defaultRightsForEnvironment(MODE_WHERE.LOCAL, "dev-auto-create")).toBe(
      STAFF_RIGHTS.JAGEX_MOD,
    );
    expect(defaultRightsForEnvironment(MODE_WHERE.WTQA, "dev-auto-create")).toBe(
      STAFF_RIGHTS.JAGEX_MOD,
    );
    expect(defaultRightsForEnvironment(MODE_WHERE.LIVE, "dev-auto-create")).toBe(
      STAFF_RIGHTS.PLAYER,
    );
    expect(defaultRightsForEnvironment(undefined, "dev-auto-create")).toBe(STAFF_RIGHTS.PLAYER);
    expect(defaultRightsForEnvironment(MODE_WHERE.WTQA, "strict")).toBe(STAFF_RIGHTS.PLAYER);
    expect(defaultRightsForEnvironment(MODE_WHERE.LOCAL, "strict")).toBe(STAFF_RIGHTS.PLAYER);
  });

  it("decodes CLIENT_CHEAT payloads and detects client startsWith prefix traps", () => {
    const typedBody = new PacketBuffer().p1(0).pjstr("  Tele  Varrock   tablet ").toUint8Array();
    expect(decodeClientCheat(typedBody)).toEqual({
      fromShortcut: false,
      raw: "  Tele  Varrock   tablet ",
      command: "tele",
      args: ["Varrock", "tablet"],
    });

    const shortcutBody = new PacketBuffer().p1(1).pjstr("tele 0,50,50,22,18").toUint8Array();
    expect(decodeClientCheat(shortcutBody)).toEqual({
      fromShortcut: true,
      raw: "tele 0,50,50,22,18",
      command: "tele",
      args: ["0,50,50,22,18"],
    });

    expect(CLIENT_PREFIX_TRAPS.length).toBe(16);
    expect(findClientPrefixTrap("pcoords")).toBe("pc");
    expect(findClientPrefixTrap("mchelp")).toBe("mc");
    expect(findClientPrefixTrap("bloomtest")).toBe("bloom");
    expect(findClientPrefixTrap("tele")).toBeUndefined();
    expect(findClientPrefixTrap("help")).toBeUndefined();
  });

  it("parses both Jagex 5-part and space-separated teleport coordinate formats", () => {
    expect(parseTeleportTarget(["0,50,50,22,18"])).toEqual({
      x: 3222,
      z: 3218,
      plane: 0,
      consumedArgs: 1,
    });
    expect(parseTeleportTarget(["2,50,53,12,32", "tablet"])).toEqual({
      x: 3212,
      z: 3424,
      plane: 2,
      consumedArgs: 1,
    });
    expect(parseTeleportTarget(["3212", "3424"])).toEqual({
      x: 3212,
      z: 3424,
      plane: undefined,
      consumedArgs: 2,
    });
    expect(parseTeleportTarget(["3212", "3424", "1", "standard"])).toEqual({
      x: 3212,
      z: 3424,
      plane: 1,
      consumedArgs: 3,
    });
    expect(parseTeleportTarget(["0,50,50,64,18"])).toBeUndefined();
    expect(parseTeleportTarget(["3212", "3424", "4"])).toBeUndefined();
    expect(parseTeleportTarget(["varrock"])).toBeUndefined();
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
