import { delay } from "@open592/engine";
import type { Coord, Player, PlayerAction } from "@open592/engine";

import { ANIM_SYMBOL, SOUND_SYMBOL, SPOTANIM_SYMBOL } from "../data/symbols.ts";

/** Supported authentic revision-592 teleport presentation styles shared by spells, teletabs, and dev tools. */
export type TeleportStyleName = "instant" | "tablet" | "standard" | "ancient" | "lunar";

/** Presentation function staging departure audio/visuals, tick delays, placement, and arrival visuals. */
export type TeleportPresentation = (player: Player, dest: Coord) => void | PlayerAction;

/** Options controlling teleport validation and cost deduction in {@link performTeleport}. */
export interface PerformTeleportOptions {
  /** Bypass {@code beforeTeleport} content vetoes and strong-queue guards (used by JMod dev tools). */
  readonly force?: boolean;
  /** Optional callback deducting runes/tablets/charges right before departure; return false to abort. */
  readonly onConsumeCost?: () => boolean;
}

/** Composable revision-592 teleport presentations built purely on typed symbols and {@link delay} generators. */
export const TELEPORT_PRESENTATIONS: Readonly<Record<TeleportStyleName, TeleportPresentation>> = {
  instant: (player, dest): void => {
    player.telejump(dest);
  },

  tablet: function* (player, dest) {
    player.playSound(SOUND_SYMBOL.teleport_tablet_break);
    player.anim(ANIM_SYMBOL.teleport_tablet_break);
    player.spotAnim(SPOTANIM_SYMBOL.teleport_tablet_glow);
    yield delay(1);
    player.anim(ANIM_SYMBOL.teleport_tablet_shrink);
    yield delay(2);
    player.telejump(dest);
    player.anim(ANIM_SYMBOL.teleport_tablet_arrive);
    yield delay(2);
    player.clearAnim();
  },

  standard: function* (player, dest) {
    player.playSound(SOUND_SYMBOL.teleport_standard);
    player.anim(ANIM_SYMBOL.teleport_standard_depart);
    player.spotAnim(SPOTANIM_SYMBOL.teleport_standard_depart);
    yield delay(3);
    player.telejump(dest);
    player.anim(ANIM_SYMBOL.teleport_standard_arrive);
    player.spotAnim(SPOTANIM_SYMBOL.teleport_standard_arrive);
    yield delay(2);
  },

  ancient: function* (player, dest) {
    player.anim(ANIM_SYMBOL.teleport_ancient_depart);
    player.spotAnim(SPOTANIM_SYMBOL.teleport_ancient_depart);
    yield delay(6);
    player.telejump(dest);
    player.spotAnim(-1);
    player.clearAnim();
    yield delay(1);
  },

  lunar: function* (player, dest) {
    player.anim(ANIM_SYMBOL.teleport_lunar_depart);
    player.spotAnim(SPOTANIM_SYMBOL.teleport_lunar_depart);
    yield delay(6);
    player.telejump(dest);
    player.spotAnim(-1);
    player.clearAnim();
    yield delay(1);
  },
};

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
