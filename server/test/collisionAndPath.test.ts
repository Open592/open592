import { describe, expect, it } from "vitest";

import { DEFAULT_LOC_CLIP } from "../src/cache/locDefinitions.ts";
import { ClipMap } from "../src/world/collisionMap.ts";
import { MovementQueue } from "../src/world/movementQueue.ts";
import { canStep, findPath } from "../src/world/pathfinder.ts";
import {
  createDefaultMaleAppearance,
  MOVE_TYPE,
  PlayerEntity,
} from "../src/world/playerAppearance.ts";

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

    const player = new PlayerEntity(1, 3210, 3210, 0, createDefaultMaleAppearance("tester"));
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
    const runner = new PlayerEntity(2, 3210, 3210, 0, createDefaultMaleAppearance("runner"));
    const runQueue = new MovementQueue(true);
    runQueue.routeTo(runner, openClip, 3214, 3210, false);
    openClip.blockTile(0, 3211, 3210);
    const aborted = runQueue.stepTick(runner, openClip);
    expect([runner.x, runner.z]).toEqual([3210, 3210]);
    expect(aborted.clearMinimapFlag).toBe(true);
  });
});
