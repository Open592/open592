import { describe, expect, it } from "vitest";

import { Player, World, createDefaultMaleAppearance } from "@open592/engine";
import { STAFF_RIGHTS, createPlayerPrivileges } from "@open592/protocol";

import {
  LANDMARK_SYMBOL,
  createCoreContentModules,
  loadContentData,
  performTeleport,
} from "../src/index.ts";

describe("@open592/content pure headless execution on @open592/engine", () => {
  it("runs symbolic dev commands and animated teleports with zero sockets, sessions, or timers", () => {
    const { symbols, locations } = loadContentData();
    const world = new World({ symbols, modules: createCoreContentModules(locations) });
    const player = new Player({
      index: 1,
      username: "HeadlessDev",
      coord: { x: 3222, z: 3218, plane: 0 },
      appearance: createDefaultMaleAppearance("HeadlessDev"),
      privileges: createPlayerPrivileges(STAFF_RIGHTS.JAGEX_MOD, 0),
      symbols,
    });
    world.addPlayer(player);

    expect(world.dispatchCommand(player, { raw: "tele ge standard", fromShortcut: false })).toBe(
      true,
    );
    expect(player.queue.contains("teleport")).toBe(true);
    expect(player.queue.isMovementLocked).toBe(true);
    player.drainEffects();

    world.tick();
    expect(player.drainEffects()).toEqual([
      { kind: "sound", id: 200, loops: 1, delayCycles: 0, volume: 255 },
    ]);

    world.tick();
    world.tick();
    world.tick();
    expect(player.coord).toEqual(locations.resolve(LANDMARK_SYMBOL.grand_exchange));
    expect(player.queue.isMovementLocked).toBe(true);

    world.tick();
    world.tick();
    expect(player.queue.isMovementLocked).toBe(false);

    expect(
      world.dispatchCommand(player, {
        raw: "anim teleport_tablet_break",
        fromShortcut: false,
      }),
    ).toBe(true);
    expect(player.pendingAnim).toEqual({ id: 9597, delay: 0 });
  });

  it("supports reusable performTeleport with beforeTeleport veto and onTeleportLand hooks", () => {
    const { symbols, locations } = loadContentData();
    const world = new World({ symbols });
    const landed: string[] = [];
    let allow = false;

    world.registerModule({
      id: "test.magic.hooks",
      register(content): void {
        content.beforeTeleport(() => allow);
        content.onTeleportLand(({ style, destination }) => {
          landed.push(`${style}@${destination.x},${destination.z}`);
        });
      },
    });

    const player = new Player({
      index: 1,
      username: "Caster",
      coord: { x: 3222, z: 3218, plane: 0 },
      appearance: createDefaultMaleAppearance("Caster"),
      symbols,
    });
    world.addPlayer(player);

    const varrock = locations.resolve(LANDMARK_SYMBOL.varrock);
    expect(varrock).toBeDefined();
    if (varrock === undefined) {
      return;
    }

    expect(performTeleport(player, varrock, "ancient")).toBe(false);
    expect(player.queue.isMovementLocked).toBe(false);

    allow = true;
    expect(performTeleport(player, varrock, "ancient")).toBe(true);
    for (let i = 0; i < 8; i += 1) {
      world.tick();
    }
    expect(player.coord).toEqual(varrock);
    expect(player.queue.isMovementLocked).toBe(false);
    expect(landed).toEqual(["ancient@3212,3424"]);
  });
});
