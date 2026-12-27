import { delay } from "@open592/engine";
import type { Coord, Player, PlayerAction, SymbolRegistry } from "@open592/engine";

/** Supported authentic revision-592 teleport presentation styles shared by spells, teletabs, and dev tools. */
export type TeleportStyleName = "instant" | "tablet" | "standard" | "ancient" | "lunar";

/** Synchronous presentation function staging departure audio/visuals, tick delays, placement, and arrival visuals. */
export type TeleportPresentation = (player: Player, dest: Coord) => void | PlayerAction;

/** Options controlling teleport validation and cost deduction in {@link performTeleport}. */
export interface PerformTeleportOptions {
  /** Bypass {@code beforeTeleport} content vetoes and strong-queue guards (used by JMod dev tools). */
  readonly force?: boolean;
  /** Optional callback deducting runes/tablets/charges right before departure; return false to abort. */
  readonly onConsumeCost?: () => boolean;
}

/** Registers cache-verified revision-592 teleport anim, spotanim, and sound symbols onto {@code symbols}. */
export function registerTeleportSymbols(symbols: SymbolRegistry): void {
  const anims: Readonly<Record<string, number>> = {
    teleport_tablet_break: 9597,
    teleport_tablet_crouch: 9598,
    teleport_standard_depart: 8939,
    teleport_standard_arrive: 8941,
    teleport_ancient_depart: 9599,
    teleport_lunar_depart: 9606,
  };
  for (const [name, id] of Object.entries(anims)) {
    if (symbols.findId("anim", name) === undefined) {
      symbols.register("anim", name, id);
    }
  }
  const spotanims: Readonly<Record<string, number>> = {
    teleport_tablet_glow: 1680,
    teleport_standard_depart: 1576,
    teleport_standard_arrive: 1577,
    teleport_ancient_depart: 1681,
    teleport_lunar_depart: 1685,
  };
  for (const [name, id] of Object.entries(spotanims)) {
    if (symbols.findId("spotanim", name) === undefined) {
      symbols.register("spotanim", name, id);
    }
  }
  const sounds: Readonly<Record<string, number>> = {
    teleport_tablet_break: 965,
    teleport_standard: 200,
  };
  for (const [name, id] of Object.entries(sounds)) {
    if (symbols.findId("sound", name) === undefined) {
      symbols.register("sound", name, id);
    }
  }
}

/** Composable revision-592 teleport presentations built purely on {@link Player} + {@link delay} generators. */
export const TELEPORT_PRESENTATIONS: Readonly<Record<TeleportStyleName, TeleportPresentation>> = {
  instant: (player, dest): void => {
    player.telejump(dest);
  },

  tablet: function* (player, dest) {
    player.playSound("teleport_tablet_break");
    player.anim("teleport_tablet_break");
    player.spotAnim("teleport_tablet_glow");
    yield delay(2);
    player.anim("teleport_tablet_crouch");
    yield delay(2);
    player.telejump(dest);
    player.clearAnim();
  },

  standard: function* (player, dest) {
    player.playSound("teleport_standard");
    player.anim("teleport_standard_depart");
    player.spotAnim("teleport_standard_depart");
    yield delay(3);
    player.telejump(dest);
    player.anim("teleport_standard_arrive");
    player.spotAnim("teleport_standard_arrive");
    yield delay(2);
  },

  ancient: function* (player, dest) {
    player.anim("teleport_ancient_depart");
    player.spotAnim("teleport_ancient_depart");
    yield delay(4);
    player.telejump(dest);
    player.clearAnim();
    yield delay(1);
  },

  lunar: function* (player, dest) {
    player.anim("teleport_lunar_depart");
    player.spotAnim("teleport_lunar_depart");
    yield delay(5);
    player.telejump(dest);
    player.clearAnim();
    yield delay(1);
  },
};

/** Named landmark coordinates available to {@code tele <landmark>}. */
export const TELEPORT_LANDMARKS: ReadonlyMap<string, Coord> = new Map([
  ["lumbridge", { x: 3222, z: 3218, plane: 0 }],
  ["lumby", { x: 3222, z: 3218, plane: 0 }],
  ["varrock", { x: 3212, z: 3424, plane: 0 }],
  ["ge", { x: 3164, z: 3485, plane: 0 }],
  ["falador", { x: 2964, z: 3378, plane: 0 }],
  ["fally", { x: 2964, z: 3378, plane: 0 }],
  ["edgeville", { x: 3087, z: 3496, plane: 0 }],
  ["edge", { x: 3087, z: 3496, plane: 0 }],
  ["draynor", { x: 3093, z: 3244, plane: 0 }],
  ["alkharid", { x: 3293, z: 3174, plane: 0 }],
  ["camelot", { x: 2757, z: 3477, plane: 0 }],
  ["ardougne", { x: 2662, z: 3305, plane: 0 }],
  ["yanille", { x: 2606, z: 3093, plane: 0 }],
  ["burthorpe", { x: 2899, z: 3544, plane: 0 }],
]);

/** Resolves a case-insensitive teleport style name, or {@code undefined} if unrecognized. */
export function resolveTeleportStyle(raw: string | undefined): TeleportStyleName | undefined {
  if (raw === undefined) {
    return undefined;
  }
  const normalized = raw.trim().toLowerCase();
  if (
    normalized === "instant" ||
    normalized === "tablet" ||
    normalized === "standard" ||
    normalized === "ancient" ||
    normalized === "lunar"
  ) {
    return normalized;
  }
  return undefined;
}

/** Resolves a case-insensitive landmark name to world coordinates, or {@code undefined} if unknown. */
export function resolveTeleportLandmark(raw: string | undefined): Coord | undefined {
  if (raw === undefined) {
    return undefined;
  }
  return TELEPORT_LANDMARKS.get(raw.trim().toLowerCase());
}

/** Executes an instant or animated teleport on {@code player} using {@link Player.queue} and {@link World.events}. */
export function performTeleport(
  player: Player,
  destination: Coord,
  styleName: TeleportStyleName = "instant",
  options: PerformTeleportOptions = {},
): boolean {
  if (options.force !== true && player.queue.hasPriority("strong")) {
    return false;
  }
  if (player.queue.contains("teleport")) {
    return false;
  }

  const world = player.world;
  const allowed =
    options.force === true ||
    world === undefined ||
    world.events.allowTeleport({ player, world, style: styleName, destination });
  if (!allowed) {
    return false;
  }
  if (options.onConsumeCost !== undefined && !options.onConsumeCost()) {
    return false;
  }

  if (styleName === "instant") {
    player.closeInterfaces();
    player.telejump(destination);
    if (world !== undefined) {
      world.events.emitTeleportLanded({ player, world, style: styleName, destination });
    }
    return true;
  }

  const present = TELEPORT_PRESENTATIONS[styleName];
  return player.queue.strong("teleport", function* () {
    player.closeInterfaces();
    player.stopMovement();
    const action = present(player, destination);
    if (action !== undefined) {
      yield* action;
    }
    if (world !== undefined) {
      world.events.emitTeleportLanded({ player, world, style: styleName, destination });
    }
  });
}
