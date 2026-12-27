import { describe, expect, it } from "vitest";

import { STAFF_RIGHTS, createPlayerPrivileges } from "@open592/protocol";

import {
  ClipMap,
  MOVE_TYPE,
  Player,
  World,
  createDefaultMaleAppearance,
  delay,
  waitUntil,
} from "../src/index.ts";
import type { ContentModule } from "../src/index.ts";

function createTestPlayer(
  world: World,
  index = 1,
  rights: 0 | 1 | 2 = STAFF_RIGHTS.JAGEX_MOD,
): Player {
  return new Player({
    index,
    username: `Player${index}`,
    coord: { x: 3222, z: 3218, plane: 0 },
    appearance: createDefaultMaleAppearance(`Player${index}`),
    privileges: createPlayerPrivileges(rights, 0),
    symbols: world.symbols,
  });
}

describe("ActionQueue synchronous generator semantics", () => {
  it("supports delay(n), waitUntil(pred), weak cancellation with finally cleanup, and strong preemption", () => {
    const world = new World();
    const clip = ClipMap.blank(3200, 3200, 104);
    const player = createTestPlayer(world);
    world.addPlayer(player, { getClip: () => clip });

    const log: string[] = [];
    let gateOpen = false;

    player.queue.weak("skilling", function* () {
      try {
        log.push("weak:start");
        yield delay(2);
        log.push("weak:mid");
        yield waitUntil(() => gateOpen);
        log.push("weak:done");
      } finally {
        log.push("weak:finally");
      }
    });

    world.tick();
    expect(log).toEqual(["weak:start"]);

    world.tick();
    expect(log).toEqual(["weak:start"]);

    world.tick();
    expect(log).toEqual(["weak:start", "weak:mid"]);

    world.tick();
    expect(log).toEqual(["weak:start", "weak:mid"]);

    player.openInterface(389, true);
    expect(player.hasModalOpen).toBe(true);
    expect(player.isBusy).toBe(true);
    player.drainEffects();

    player.movement.routeTo(player, clip, 3225, 3218, false);

    player.queue.strong("teleport", function* () {
      log.push("strong:depart");
      yield delay(2);
      player.telejump({ x: 3250, z: 3250, plane: 0 });
      log.push("strong:arrive");
    });

    expect(player.hasModalOpen).toBe(false);
    expect(player.drainEffects()).toEqual([{ kind: "if_close_modal" }]);
    expect(log).toEqual(["weak:start", "weak:mid", "weak:finally"]);
    expect(player.queue.isMovementLocked).toBe(true);

    world.tick();
    expect(log).toEqual(["weak:start", "weak:mid", "weak:finally", "strong:depart"]);
    expect(player.coord).toEqual({ x: 3222, z: 3218, plane: 0 });

    world.tick();
    expect(player.coord).toEqual({ x: 3222, z: 3218, plane: 0 });
    expect(player.queue.isMovementLocked).toBe(true);

    world.tick();
    expect(log).toEqual([
      "weak:start",
      "weak:mid",
      "weak:finally",
      "strong:depart",
      "strong:arrive",
    ]);
    expect(player.coord).toEqual({ x: 3250, z: 3250, plane: 0 });
    expect(player.queue.isMovementLocked).toBe(false);

    gateOpen = true;
    world.tick();
    expect(log).not.toContain("weak:done");
  });

  it("pauses normal actions behind modals, keeps soft actions running, and fast-forwards long actions on logout", () => {
    const world = new World();
    const player = createTestPlayer(world);
    world.addPlayer(player);

    const log: string[] = [];
    player.openInterface(389, true);

    player.queue.normal("deferred_reward", function* () {
      log.push("normal:step1");
      yield delay(1);
      log.push("normal:step2");
    });

    player.queue.soft("poison_tick", function* () {
      log.push("soft:step1");
      yield delay(1);
      log.push("soft:step2");
    });

    player.queue.long("logout_safe", function* () {
      log.push("long:step1");
      yield delay(5);
      log.push("long:completed");
    });

    world.tick();
    expect(log).toEqual(["soft:step1"]);

    world.tick();
    expect(log).toEqual(["soft:step1", "soft:step2"]);

    player.closeInterfaces();
    world.tick();
    expect(log).toEqual(["soft:step1", "soft:step2", "normal:step1", "long:step1"]);

    world.removePlayer(player.index, player);
    expect(log).toEqual([
      "soft:step1",
      "soft:step2",
      "normal:step1",
      "long:step1",
      "long:completed",
    ]);
    expect(player.queue.size).toBe(0);
    expect(player.world).toBeUndefined();
  });

  it("distinguishes smooth 1-tile p_teleport steps from multi-tile p_telejump snaps", () => {
    const world = new World();
    const player = createTestPlayer(world);
    world.addPlayer(player);

    player.teleport({ x: 3223, z: 3218, plane: 0 });
    expect(player.coord).toEqual({ x: 3223, z: 3218, plane: 0 });
    expect(player.step).toEqual([1, 0]);
    expect(player.teleported).toBe(false);
    expect(player.pendingMoveType).toBe(MOVE_TYPE.WALK);

    player.clearTick();
    player.teleport({ x: 3225, z: 3218, plane: 0 });
    expect(player.coord).toEqual({ x: 3225, z: 3218, plane: 0 });
    expect(player.step).toBeUndefined();
    expect(player.teleported).toBe(true);
    expect(player.pendingTempMoveType).toBe(MOVE_TYPE.TELEPORT);
  });
});

describe("ContentModule and ContentRegistrar unified world API", () => {
  it("mounts modules, resolves symbolic handlers, runs generator commands, and enforces lifecycle hooks", () => {
    const world = new World();
    world.symbols
      .register("loc", "lumbridge_bank_booth", 36_786)
      .register("interface", "bank_screen", 762)
      .register("item", "varrock_teletab", 8007)
      .register("npc", "banker", 494);

    const events: string[] = [];

    const testModule: ContentModule = {
      id: "test.content",
      register(content): void {
        content.onLogin((p) => {
          events.push(`login:${p.username}`);
        });
        content.onLogout((p) => {
          events.push(`logout:${p.username}`);
        });
        content.beforeTeleport((ev) => {
          events.push(`beforeTele:${ev.style}`);
          return ev.destination.plane === 0;
        });
        content.onTeleportLand((ev) => {
          events.push(`landed:${ev.destination.x},${ev.destination.z}`);
        });
        content.onLocOp("lumbridge_bank_booth", 1, ({ player }) => {
          player.openInterface("bank_screen", true);
        });
        content.onButton("bank_screen", 12, () => {
          events.push("bank:button12");
        });
        content.onItemOp("varrock_teletab", 1, () => {
          events.push("item:break");
        });
        content.onNpcOp("banker", 2, () => {
          events.push("npc:bank");
        });
        content.onCommand(
          {
            name: "countdown",
            category: "content",
            minRights: STAFF_RIGHTS.JAGEX_MOD,
            usage: "countdown",
            summary: "Demo generator command.",
          },
          function* ({ player }) {
            player.messages.console.print("3");
            yield delay(1);
            player.messages.console.print("go");
          },
        );
      },
    };

    world.registerModule(testModule);
    expect(() => world.registerModule(testModule)).toThrow(/Duplicate content module/u);

    const player = createTestPlayer(world);
    world.addPlayer(player);
    expect(events).toEqual(["login:Player1"]);

    const teleDest = { x: 3200, z: 3200, plane: 0 };
    expect(
      world.events.allowTeleport({
        player,
        world,
        style: "standard",
        destination: { ...teleDest, plane: 1 },
      }),
    ).toBe(false);
    expect(
      world.events.allowTeleport({ player, world, style: "standard", destination: teleDest }),
    ).toBe(true);
    world.events.emitTeleportLanded({ player, world, style: "standard", destination: teleDest });

    const locHandler = world.events.findLocOp(36_786, 1);
    expect(locHandler).toBeDefined();
    locHandler?.({
      player,
      world,
      locId: 36_786,
      option: 1,
      coord: { x: 3208, z: 3220, plane: 2 },
    });
    expect(player.hasModalOpen).toBe(true);
    player.closeInterfaces();
    player.drainEffects();

    expect(world.events.findButton(762, 12)).toBeDefined();
    expect(world.events.findItemOp(8007, 1)).toBeDefined();
    expect(world.events.findNpcOp(494, 2)).toBeDefined();

    const dispatched = world.dispatchCommand(player, { raw: "countdown", fromShortcut: false });
    expect(dispatched).toBe(true);

    world.tick();
    expect(player.drainEffects().map((e) => (e.kind === "message" ? e.text : e.kind))).toEqual([
      "3",
    ]);

    world.tick();
    expect(player.drainEffects().map((e) => (e.kind === "message" ? e.text : e.kind))).toEqual([
      "go",
    ]);

    world.removePlayer(player.index, player);
    expect(events).toEqual([
      "login:Player1",
      "beforeTele:standard",
      "beforeTele:standard",
      "landed:3200,3200",
      "logout:Player1",
    ]);
  });
});
