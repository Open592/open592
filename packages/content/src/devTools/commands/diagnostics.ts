import process from "node:process";

import { CLIP_FLAGS } from "@open592/engine";
import type { CommandEvent, ContentRegistrar, SymbolCategory } from "@open592/engine";
import { STAFF_RIGHTS } from "@open592/protocol";

const DIRECTION_BITS: readonly (readonly [number, string])[] = [
  [CLIP_FLAGS.WALL_NW, "NW"],
  [CLIP_FLAGS.WALL_N, "N"],
  [CLIP_FLAGS.WALL_NE, "NE"],
  [CLIP_FLAGS.WALL_E, "E"],
  [CLIP_FLAGS.WALL_SE, "SE"],
  [CLIP_FLAGS.WALL_S, "S"],
  [CLIP_FLAGS.WALL_SW, "SW"],
  [CLIP_FLAGS.WALL_W, "W"],
  [CLIP_FLAGS.OCCUPIED, "OCCUPIED"],
];

function parseIntArg(raw: string | undefined): number | undefined {
  if (raw === undefined || !/^-?\d+$/u.test(raw)) {
    return undefined;
  }
  const value = Number(raw);
  return Number.isSafeInteger(value) ? value : undefined;
}

function resolveNumericOrSymbol(
  event: CommandEvent,
  category: SymbolCategory,
  raw: string | undefined,
): number | undefined {
  const parsed = parseIntArg(raw);
  if (parsed !== undefined) {
    return parsed;
  }
  if (raw === undefined) {
    return undefined;
  }
  return event.world.symbols.findId(category, raw);
}

function decodeTierBits(flags: number, shift: number): string {
  const shifted = flags >>> shift;
  const active: string[] = [];
  for (const [bit, label] of DIRECTION_BITS) {
    if ((shifted & bit) === bit) {
      active.push(label);
    }
  }
  return active.length === 0 ? "none" : active.join(",");
}

function inspectClipTile(event: CommandEvent): void {
  const { player, world, args } = event;
  const output = player.messages.console;
  const clip = world.getClipFor(player);
  if (clip === undefined) {
    output.error("Collision map is not loaded (cache unavailable).");
    return;
  }
  const x = args[0] === undefined ? player.x : parseIntArg(args[0]);
  const z = args[1] === undefined ? player.z : parseIntArg(args[1]);
  const plane = args[2] === undefined ? player.plane : parseIntArg(args[2]);
  if (x === undefined || z === undefined || plane === undefined || plane < 0 || plane > 3) {
    output.error("Usage: clip [x z [plane]]");
    return;
  }
  const raw = clip.flags(plane, x, z);
  const hex = `0x${(raw >>> 0).toString(16).padStart(8, "0")}`;
  const specials: string[] = [];
  if ((raw & CLIP_FLAGS.FLOOR_DECORATION) !== 0) {
    specials.push("FLOOR_DECO");
  }
  if ((raw & CLIP_FLAGS.BLOCKED_TILE) !== 0) {
    specials.push("BLOCKED_TILE");
  }
  output.print(`Tile (${x}, ${z}, ${plane}) flags=${hex} special=${specials.join(",") || "none"}`);
  output.print(`Tier1(move): ${decodeTierBits(raw, 0)}`);
  output.print(`Tier2(proj): ${decodeTierBits(raw, CLIP_FLAGS.PROJECTILE_SHIFT)}`);
  output.print(`Tier3(route): ${decodeTierBits(raw, CLIP_FLAGS.ROUTE_SHIFT)}`);
}

/** Registers diagnostic commands ({@code clip}, {@code anim}, {@code gfx}, {@code sound}, {@code serverstats}, {@code rebuild}). */
export function registerDiagnosticCommands(content: ContentRegistrar): void {
  content.onCommand(
    {
      name: "clip",
      category: "diagnostics",
      minRights: STAFF_RIGHTS.JAGEX_MOD,
      usage: "clip [x z [plane]]",
      summary: "Inspect Tier 1/2/3 collision flags at current or target tile.",
    },
    inspectClipTile,
  );

  content.onCommand(
    {
      name: "anim",
      aliases: ["seq"],
      category: "diagnostics",
      minRights: STAFF_RIGHTS.JAGEX_MOD,
      usage: "anim <id|symbol|reset> [delay]",
      summary: "Play or reset (-1) an Archive 20 player animation sequence.",
    },
    (event) => {
      const { player, args } = event;
      const raw = args[0]?.toLowerCase();
      const id = raw === "reset" ? -1 : resolveNumericOrSymbol(event, "anim", args[0]);
      const delay = args[1] === undefined ? 0 : parseIntArg(args[1]);
      if (id === undefined || delay === undefined || id < -1 || id > 65_534) {
        player.messages.console.error("Usage: anim <id|symbol|reset> [delay]");
        return;
      }
      player.anim(id, Math.max(0, Math.min(255, delay)));
      player.messages.console.print(
        id === -1 ? "Animation reset." : `Playing anim ${id} (delay=${delay}).`,
      );
    },
  );

  content.onCommand(
    {
      name: "gfx",
      aliases: ["spotanim"],
      category: "diagnostics",
      minRights: STAFF_RIGHTS.JAGEX_MOD,
      usage: "gfx <id|symbol|reset> [height] [delay] [slot]",
      summary: "Play or clear (-1) an Archive 21 spot-animation on slot 1 or 2.",
    },
    (event) => {
      const { player, args } = event;
      const raw = args[0]?.toLowerCase();
      const id = raw === "reset" ? -1 : resolveNumericOrSymbol(event, "spotanim", args[0]);
      const height = args[1] === undefined ? 0 : parseIntArg(args[1]);
      const delay = args[2] === undefined ? 0 : parseIntArg(args[2]);
      const rawSlot = args[3] === undefined ? 1 : parseIntArg(args[3]);
      if (
        id === undefined ||
        height === undefined ||
        delay === undefined ||
        rawSlot === undefined ||
        id < -1 ||
        id > 65_534 ||
        (rawSlot !== 1 && rawSlot !== 2)
      ) {
        player.messages.console.error("Usage: gfx <id|symbol|reset> [height] [delay] [1|2]");
        return;
      }
      player.spotAnim(id, { height, delay, slot: rawSlot });
      player.messages.console.print(
        id === -1
          ? `Cleared spot-anim slot ${rawSlot}.`
          : `Playing gfx ${id} (height=${height}, delay=${delay}, slot=${rawSlot}).`,
      );
    },
  );

  content.onCommand(
    {
      name: "sound",
      aliases: ["synth"],
      category: "diagnostics",
      minRights: STAFF_RIGHTS.JAGEX_MOD,
      usage: "sound <id|symbol> [loops] [delay] [volume]",
      summary: "Play an Archive 4 synth sound effect via SYNTH_SOUND (19).",
    },
    (event) => {
      const { player, args } = event;
      const id = resolveNumericOrSymbol(event, "sound", args[0]);
      const loops = args[1] === undefined ? 1 : parseIntArg(args[1]);
      const delayCycles = args[2] === undefined ? 0 : parseIntArg(args[2]);
      const volume = args[3] === undefined ? 255 : parseIntArg(args[3]);
      if (
        id === undefined ||
        loops === undefined ||
        delayCycles === undefined ||
        volume === undefined
      ) {
        player.messages.console.error("Usage: sound <id|symbol> [loops] [delay] [volume]");
        return;
      }
      player.playSound(id, { loops, delayCycles, volume });
      player.messages.console.print(`Playing synth sound ${id} (loops=${loops}, vol=${volume}).`);
    },
  );

  content.onCommand(
    {
      name: "serverstats",
      aliases: ["stats"],
      category: "diagnostics",
      minRights: STAFF_RIGHTS.JAGEX_MOD,
      usage: "serverstats",
      summary: "Show world tick, player count, loaded XTEA keys, and Node memory.",
    },
    ({ player, world }) => {
      const mem = process.memoryUsage();
      const rssMb = (mem.rss / 1_048_576).toFixed(1);
      const heapMb = (mem.heapUsed / 1_048_576).toFixed(1);
      player.messages.console.print(
        `Tick: ${world.clock.tick} | Players: ${world.playerCount} | XTEA keys: ${world.xteaKeyCount} | RSS: ${rssMb}MB | Heap: ${heapMb}MB`,
      );
    },
  );

  content.onCommand(
    {
      name: "rebuild",
      category: "diagnostics",
      minRights: STAFF_RIGHTS.JAGEX_MOD,
      usage: "rebuild",
      summary: "Force a server REBUILD_NORMAL scene refresh centered on the player.",
    },
    ({ player }) => {
      player.forceRebuildScene();
      player.messages.console.print(`Requested REBUILD_NORMAL at (${player.x}, ${player.z}).`);
    },
  );
}
