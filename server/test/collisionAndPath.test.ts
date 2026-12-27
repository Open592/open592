import fs from "node:fs";
import path from "node:path";
import { describe, expect, it } from "vitest";

import {
  CLIP_FLAGS,
  CacheStore,
  ClipMap,
  ClipSource,
  DEFAULT_LOC_CLIP,
  MOVE_TYPE,
  MovementQueue,
  Player,
  canStep,
  createDefaultMaleAppearance,
  decodeLocDefinition,
  findPath,
  loadXteaKeysFromFile,
} from "@open592/world";

describe("ClipMap, pathfinder, and MovementQueue", () => {
  it("routes around walls, forbids diagonal corner cutting, and enforces perimeter bounds", () => {
    const clip = ClipMap.blank(3200, 3200, 104);
    for (let z = 3210; z <= 3216; z += 1) {
      clip.blockTile(0, 3220, z);
    }

    const detour = findPath(clip, 0, 3218, 3213, 3222, 3213);
    expect(detour.exact).toBe(true);
    expect(detour.waypoints.at(-1)).toEqual({ x: 3222, z: 3213 });
    expect(detour.waypoints.length).toBeGreaterThan(1);

    expect(canStep(clip, 0, 3219, 3210, 1, 0)).toBe(false);
    expect(canStep(clip, 0, 3219, 3209, 1, 1)).toBe(false);

    const blockedApproach = findPath(clip, 0, 3218, 3213, 3220, 3213, true);
    expect(blockedApproach.exact).toBe(false);
    expect(blockedApproach.waypoints.at(-1)).toEqual({ x: 3219, z: 3213 });

    const perimeterTarget = findPath(clip, 0, 3210, 3210, 3200, 3210, false);
    expect(perimeterTarget.exact).toBe(false);
    expect(perimeterTarget.waypoints).toEqual([]);
  });

  it("handles wall edges, walking, running, right-angle run corners, and live clip aborts", () => {
    const clip = ClipMap.blank(3200, 3200, 104);
    clip.placeLoc(0, 0, 2, 3220, 3220, DEFAULT_LOC_CLIP);
    expect(canStep(clip, 0, 3220, 3220, 1, 0)).toBe(false);
    expect(canStep(clip, 0, 3221, 3220, -1, 0)).toBe(false);
    expect(canStep(clip, 0, 3220, 3220, 0, 1)).toBe(true);

    const player = new Player({
      index: 1,
      username: "tester",
      coord: { x: 3210, z: 3210, plane: 0 },
      appearance: createDefaultMaleAppearance("tester"),
    });
    const movement = new MovementQueue(false);
    movement.routeTo(player, clip, 3213, 3210, false);

    movement.stepTick(player, clip);
    expect([player.x, player.z]).toEqual([3211, 3210]);
    expect(player.step).toEqual([1, 0]);
    expect(player.pendingMoveType).toBe(MOVE_TYPE.WALK);

    movement.toggleRunMode();
    const outcome = movement.stepTick(player, clip);
    expect([player.x, player.z]).toEqual([3213, 3210]);
    expect(player.step).toEqual([2, 0]);
    expect(player.running).toBe(true);
    expect(player.pendingMoveType).toBe(MOVE_TYPE.RUN);
    expect(outcome.clearMinimapFlag).toBe(true);

    const openClip = ClipMap.blank(3200, 3200, 104);
    const runner = new Player({
      index: 2,
      username: "runner",
      coord: { x: 3210, z: 3210, plane: 0 },
      appearance: createDefaultMaleAppearance("runner"),
    });
    const runQueue = new MovementQueue(true);
    runQueue.routeTo(runner, openClip, 3214, 3210, false);
    openClip.blockTile(0, 3211, 3210);
    const aborted = runQueue.stepTick(runner, openClip);
    expect([runner.x, runner.z]).toEqual([3210, 3210]);
    expect(aborted.clearMinimapFlag).toBe(true);
  });

  it("keeps Tier 1 physical collision on opcode-74 locs while clearing Tier 3 route blockers", () => {
    const bankBoothDef = decodeLocDefinition(Uint8Array.from([18, 74, 0]));
    expect(bankBoothDef.clipType).toBe(2);
    expect(bankBoothDef.blockProjectile).toBe(false);
    expect(bankBoothDef.blockRoute).toBe(false);

    const walkableOp74Def = decodeLocDefinition(Uint8Array.from([17, 74, 0]));
    expect(walkableOp74Def.clipType).toBe(0);
    expect(walkableOp74Def.blockProjectile).toBe(false);
    expect(walkableOp74Def.blockRoute).toBe(false);

    const clip = ClipMap.blank(3000, 3300, 104);
    for (let x = 3010; x <= 3015; x += 1) {
      clip.placeLoc(0, 10, 0, x, 3354, bankBoothDef);
    }

    const boothFlags = clip.flags(0, 3012, 3354);
    expect(boothFlags & CLIP_FLAGS.OCCUPIED).toBe(CLIP_FLAGS.OCCUPIED);
    expect(boothFlags & (CLIP_FLAGS.OCCUPIED << CLIP_FLAGS.PROJECTILE_SHIFT)).toBe(0);
    expect(boothFlags & (CLIP_FLAGS.OCCUPIED << CLIP_FLAGS.ROUTE_SHIFT)).toBe(0);
    expect(clip.isBlocked(0, 3012, 3354)).toBe(true);
    expect(canStep(clip, 0, 3012, 3355, 0, -1)).toBe(false);

    const approachBooth = findPath(clip, 0, 3012, 3356, 3012, 3354, true);
    expect(approachBooth.exact).toBe(false);
    expect(approachBooth.waypoints).toEqual([{ x: 3012, z: 3355 }]);

    const alongCounter = findPath(clip, 0, 3010, 3355, 3013, 3354, true);
    expect(alongCounter.exact).toBe(false);
    expect(alongCounter.waypoints.at(-1)).toEqual({ x: 3013, z: 3355 });

    const alreadyAdjacent = findPath(clip, 0, 3012, 3355, 3012, 3354, true);
    expect(alreadyAdjacent.exact).toBe(false);
    expect(alreadyAdjacent.waypoints).toEqual([]);

    const op74WallDef = decodeLocDefinition(Uint8Array.from([74, 0]));
    clip.placeLoc(0, 0, 2, 3020, 3360, op74WallDef);
    const wallFlags = clip.flags(0, 3020, 3360);
    expect(wallFlags & CLIP_FLAGS.WALL_E).toBe(CLIP_FLAGS.WALL_E);
    expect(wallFlags & (CLIP_FLAGS.WALL_E << CLIP_FLAGS.PROJECTILE_SHIFT)).toBe(
      CLIP_FLAGS.WALL_E << CLIP_FLAGS.PROJECTILE_SHIFT,
    );
    expect(wallFlags & (CLIP_FLAGS.WALL_E << CLIP_FLAGS.ROUTE_SHIFT)).toBe(0);
    expect(canStep(clip, 0, 3020, 3360, 1, 0)).toBe(false);
    expect(canStep(clip, 0, 3021, 3360, -1, 0)).toBe(false);
  });

  it("blocks walking into live revision-592 bank booths when cache is present", () => {
    const parent = path.resolve(import.meta.dirname, "..", "..", "..");
    const cacheDir = [
      path.join(parent, "open592-nonfree", "cache", "original"),
      path.join(parent, "file-server", "etc", "cache"),
      path.join(parent, "rs2-file-server", "cache"),
    ].find((candidate) => fs.existsSync(path.join(candidate, "main_file_cache.dat2")));
    const keysPath = [
      ...(cacheDir === undefined ? [] : [path.join(cacheDir, "keys.json")]),
      path.join(parent, "open592-nonfree", "reference", "cache", "derived", "keys.json"),
    ].find((candidate) => fs.existsSync(candidate));
    if (cacheDir === undefined || keysPath === undefined) {
      return;
    }

    const store = new CacheStore(cacheDir);
    try {
      const source = new ClipSource(store, loadXteaKeysFromFile(keysPath));

      const fallyBaseX = ((3012 >>> 3) - 6) * 8;
      const fallyBaseZ = ((3355 >>> 3) - 6) * 8;
      const fallyClip = source.build(fallyBaseX, fallyBaseZ, 104);
      expect(fallyClip.isBlocked(0, 3012, 3355)).toBe(false);
      expect(fallyClip.isBlocked(0, 3012, 3354)).toBe(true);
      expect(fallyClip.flags(0, 3012, 3354) & CLIP_FLAGS.OCCUPIED).toBe(CLIP_FLAGS.OCCUPIED);
      expect(fallyClip.flags(0, 3012, 3354) & (CLIP_FLAGS.OCCUPIED << CLIP_FLAGS.ROUTE_SHIFT)).toBe(
        0,
      );
      expect(canStep(fallyClip, 0, 3012, 3355, 0, -1)).toBe(false);

      const walkToBooth = findPath(fallyClip, 0, 3012, 3356, 3012, 3354, true);
      expect(walkToBooth.exact).toBe(false);
      expect(walkToBooth.waypoints.at(-1)).toEqual({ x: 3012, z: 3355 });

      const lumbyBaseX = ((3208 >>> 3) - 6) * 8;
      const lumbyBaseZ = ((3220 >>> 3) - 6) * 8;
      const lumbyClip = source.build(lumbyBaseX, lumbyBaseZ, 104);
      expect(lumbyClip.isBlocked(2, 3208, 3221)).toBe(true);
      expect(lumbyClip.isBlocked(2, 3207, 3221)).toBe(true);
      expect(lumbyClip.flags(2, 3208, 3221) & (CLIP_FLAGS.OCCUPIED << CLIP_FLAGS.ROUTE_SHIFT)).toBe(
        0,
      );
      expect(lumbyClip.flags(2, 3207, 3221) & (CLIP_FLAGS.OCCUPIED << CLIP_FLAGS.ROUTE_SHIFT)).toBe(
        CLIP_FLAGS.OCCUPIED << CLIP_FLAGS.ROUTE_SHIFT,
      );

      const alKharidBaseX = ((3269 >>> 3) - 6) * 8;
      const alKharidBaseZ = ((3164 >>> 3) - 6) * 8;
      const alKharidClip = source.build(alKharidBaseX, alKharidBaseZ, 104);
      expect(alKharidClip.isBlocked(0, 3268, 3164)).toBe(true);
      expect(alKharidClip.isBlocked(0, 3269, 3164)).toBe(false);
    } finally {
      store.close();
    }
  });
});
