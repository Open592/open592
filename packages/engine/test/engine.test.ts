import { describe, expect, it } from "vitest";

import { MESSAGE_KIND, STAFF_RIGHTS, createPlayerPrivileges } from "@open592/protocol";

import {
  ClipMap,
  MOVE_TYPE,
  Player,
  SymbolRegistry,
  World,
  coordEquals,
  coordOffset,
  createCoord,
  createDefaultMaleAppearance,
  decomposeCoord,
  packCoord,
  unpackCoord,
} from "../src/index.ts";

describe("@open592/engine pure headless simulation kernel", () => {
  it("clamps, packs, unpacks, and decomposes immutable Coord values", () => {
    const lumby = createCoord(3222, 3218, 0);
    expect(coordEquals(unpackCoord(packCoord(lumby)), lumby)).toBe(true);
    expect(decomposeCoord(lumby)).toEqual({
      plane: 0,
      mapX: 50,
      mapZ: 50,
      localX: 22,
      localZ: 18,
      regionId: (50 << 8) | 50,
    });
    expect(coordOffset(lumby, 10, -2, 1)).toEqual({ x: 3232, z: 3216, plane: 1 });
    expect(createCoord(-5, 99_999, 9)).toEqual({ x: 0, z: 16_383, plane: 3 });
  });

  it("resolves symbolic anim, spotanim, and sound names via SymbolRegistry and rejects duplicates", () => {
    const symbols = new SymbolRegistry()
      .registerAll("anim", { teleport_standard_depart: 8939, teleport_standard_arrive: 8941 })
      .register("spotanim", "teleport_standard_depart", 1576)
      .register("sound", "teleport_standard", 200);

    expect(symbols.resolve("anim", "teleport_standard_depart")).toBe(8939);
    expect(symbols.resolve("anim", 9597)).toBe(9597);
    expect(symbols.findName("sound", 200)).toBe("teleport_standard");
    expect(() => symbols.register("anim", "teleport_standard_depart", 1234)).toThrow(/Duplicate/u);
    expect(() => symbols.resolve("anim", "nonexistent_seq")).toThrow(/Unknown anim symbol/u);
  });

  it("executes multi-phase World.tick() in lockstep so all players move before any player syncs", () => {
    const world = new World();
    world.symbols.register("anim", "wave", 863).register("sound", "chime", 200);
    const clip = ClipMap.blank(3200, 3200, 104);

    const p1 = new Player({
      index: 1,
      username: "Alice",
      coord: { x: 3210, z: 3210, plane: 0 },
      appearance: createDefaultMaleAppearance("Alice"),
      privileges: createPlayerPrivileges(STAFF_RIGHTS.JAGEX_MOD),
      symbols: world.symbols,
    });
    const p2 = new Player({
      index: 2,
      username: "Bob",
      coord: { x: 3220, z: 3210, plane: 0 },
      appearance: createDefaultMaleAppearance("Bob"),
      symbols: world.symbols,
    });

    const phaseLog: string[] = [];
    world.addPlayer(p1, {
      onActionTick: () => {
        phaseLog.push("action:1");
        return false;
      },
      getClip: () => clip,
      onSync: () => {
        phaseLog.push(`sync:1(p1=${p1.x},p2=${p2.x},p2step=${p2.step?.join(",") ?? "none"})`);
      },
    });
    world.addPlayer(p2, {
      onActionTick: () => {
        phaseLog.push("action:2");
        return false;
      },
      getClip: () => clip,
      onSync: () => {
        phaseLog.push(`sync:2(p1=${p1.x},p2=${p2.x},p1step=${p1.step?.join(",") ?? "none"})`);
      },
    });

    p1.movement.routeTo(p1, clip, 3211, 3210, false);
    p2.movement.routeTo(p2, clip, 3221, 3210, false);
    p1.playAnim("wave");
    p1.playSound("chime");
    p1.messages.sendGame("Hello headless world!");

    expect(world.tick()).toBe(1);
    expect(phaseLog).toEqual([
      "action:1",
      "action:2",
      "sync:1(p1=3211,p2=3221,p2step=1,0)",
      "sync:2(p1=3211,p2=3221,p1step=1,0)",
    ]);
    expect(p1.isIdle()).toBe(true);
    expect(p2.isIdle()).toBe(true);
    expect(p1.lastSyncedX).toBe(3211);
    expect(p2.lastSyncedX).toBe(3221);

    const effects = p1.drainEffects();
    expect(effects).toEqual([
      { kind: "sound", id: 200, loops: 1, delayCycles: 0, volume: 255 },
      {
        kind: "message",
        messageKind: MESSAGE_KIND.GAME,
        text: "Hello headless world!",
        sender: "",
      },
    ]);

    p1.telejump({ x: 3250, z: 3250, plane: 2 });
    expect(p1.coord).toEqual({ x: 3250, z: 3250, plane: 2 });
    expect(p1.teleported).toBe(true);
    expect(p1.pendingTempMoveType).toBe(MOVE_TYPE.TELEPORT);
    expect(p1.captureSnapshot().plane).toBe(2);
  });
});
