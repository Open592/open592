import type { PlayerEntity } from "./playerAppearance.ts";

/** Supported authentic revision-592 teleportation styles shared by dev tools, teletabs, and spells. */
export type TeleportStyleName = "instant" | "tablet" | "standard" | "ancient" | "lunar";

/** Archive 20 animation sequence request. */
export interface AnimRequest {
  /** {@code SeqType} id, or {@code -1} to cancel an active sequence. */
  readonly id: number;
  /** Optional start delay in 20ms client cycles (defaults to 0). */
  readonly delay?: number;
}

/** Archive 21 graphical spot-animation request. */
export interface SpotAnimRequest {
  /** {@code SpotAnimType} id, or {@code -1} to clear the slot. */
  readonly id: number;
  /** Optional vertical height offset in client units (defaults to 0). */
  readonly height?: number;
  /** Optional start delay in 20ms client cycles (defaults to 0). */
  readonly delay?: number;
  /** Optional packed rotation/flags byte (defaults to 0). */
  readonly rotation?: number;
  /** Attachment slot ({@code 1} = mask {@code 0x1000}, {@code 2} = mask {@code 0x40000}; defaults to 1). */
  readonly slot?: 1 | 2;
}

/** Archive 4 synthesized sound effect request sent via {@code ServerProt.SYNTH_SOUND} (opcode 19). */
export interface SynthSoundRequest {
  /** Synth sound archive id. */
  readonly id: number;
  /** Repeat count (defaults to 1). */
  readonly loops?: number;
  /** Start delay in 20ms client cycles (defaults to 0). */
  readonly delayCycles?: number;
  /** Output volume ({@code 0..255}, defaults to 255). */
  readonly volume?: number;
}

/** Absolute world target coordinate for a teleport. */
export interface TeleportDestination {
  /** Absolute X coordinate ({@code 0..16383}). */
  readonly x: number;
  /** Absolute Z coordinate ({@code 0..16383}). */
  readonly z: number;
  /** Plane index ({@code 0..3}). */
  readonly plane: number;
}

/** Declarative multi-tick animation, graphic, sound, and lock schedule for a teleport style. */
export interface TeleportStyle {
  /** Canonical style name. */
  readonly name: TeleportStyleName;
  /** Optional animation played on tick 0 (departure). */
  readonly departAnim?: AnimRequest;
  /** Optional spot-animation played on tick 0 (departure). */
  readonly departSpotAnim?: SpotAnimRequest;
  /** Optional synth sound emitted on tick 0 (departure). */
  readonly departSound?: SynthSoundRequest;
  /** Optional intermediate tick offset for two-stage departures (e.g. teletab shrink crouch). */
  readonly midTick?: number;
  /** Optional animation played at {@link midTick}. */
  readonly midAnim?: AnimRequest;
  /** Tick offset when GPI coordinates jump to the destination ({@code 0} = immediate). */
  readonly transferTick: number;
  /** Optional animation played on {@link transferTick} at the destination. */
  readonly arriveAnim?: AnimRequest;
  /** Optional spot-animation played on {@link transferTick} at the destination. */
  readonly arriveSpotAnim?: SpotAnimRequest;
  /** Tick offset when player movement unlocks. */
  readonly unlockTick: number;
}

/** Verified revision-592 teleport presets whose sequence and spot-animation durations match Archive 20/21. */
export const TELEPORT_STYLES: Readonly<Record<TeleportStyleName, TeleportStyle>> = {
  instant: {
    name: "instant",
    transferTick: 0,
    unlockTick: 0,
  },
  tablet: {
    name: "tablet",
    departAnim: { id: 9597 },
    departSpotAnim: { id: 1680 },
    departSound: { id: 965 },
    midTick: 2,
    midAnim: { id: 9598 },
    transferTick: 4,
    arriveAnim: { id: -1 },
    unlockTick: 4,
  },
  standard: {
    name: "standard",
    departAnim: { id: 8939 },
    departSpotAnim: { id: 1576 },
    departSound: { id: 200 },
    transferTick: 3,
    arriveAnim: { id: 8941 },
    arriveSpotAnim: { id: 1577 },
    unlockTick: 5,
  },
  ancient: {
    name: "ancient",
    departAnim: { id: 9599 },
    departSpotAnim: { id: 1681 },
    transferTick: 4,
    arriveAnim: { id: -1 },
    unlockTick: 5,
  },
  lunar: {
    name: "lunar",
    departAnim: { id: 9606 },
    departSpotAnim: { id: 1685 },
    transferTick: 5,
    arriveAnim: { id: -1 },
    unlockTick: 6,
  },
};

/** Named landmark coordinates available to {@code tele <landmark>}. */
export const TELEPORT_LANDMARKS: ReadonlyMap<string, TeleportDestination> = new Map([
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
export function resolveTeleportStyle(raw: string | undefined): TeleportStyle | undefined {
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
    return TELEPORT_STYLES[normalized];
  }
  return undefined;
}

/** Resolves a case-insensitive landmark name to world coordinates, or {@code undefined} if unknown. */
export function resolveTeleportLandmark(raw: string | undefined): TeleportDestination | undefined {
  if (raw === undefined) {
    return undefined;
  }
  return TELEPORT_LANDMARKS.get(raw.trim().toLowerCase());
}

/** Result returned by {@link TeleportController.tick} on each 600ms game tick. */
export interface TeleportTickOutcome {
  /** True on the tick coordinates actually transferred to the destination. */
  readonly transferred: boolean;
}

interface ActiveTeleport {
  readonly destination: TeleportDestination;
  readonly style: TeleportStyle;
  elapsedTicks: number;
}

function clampDestination(dest: TeleportDestination): TeleportDestination {
  return {
    x: Math.max(0, Math.min(16_383, Math.trunc(dest.x))),
    z: Math.max(0, Math.min(16_383, Math.trunc(dest.z))),
    plane: Math.max(0, Math.min(3, Math.trunc(dest.plane))),
  };
}

function applyAnim(player: PlayerEntity, anim: AnimRequest | undefined): void {
  if (anim !== undefined) {
    player.playAnim(anim.id, anim.delay ?? 0);
  }
}

function applySpotAnim(player: PlayerEntity, spot: SpotAnimRequest | undefined): void {
  if (spot !== undefined) {
    player.playSpotAnim(
      spot.id,
      spot.height ?? 0,
      spot.delay ?? 0,
      spot.rotation ?? 0,
      spot.slot ?? 1,
    );
  }
}

/** Deterministic per-session state machine driving instant and animated multi-tick teleports. */
export class TeleportController {
  #active: ActiveTeleport | undefined;

  /** Returns true while an animated teleport is in flight and player movement must remain locked. */
  get isLocked(): boolean {
    return this.#active !== undefined;
  }

  /** Initiates a teleport; returns false if another animated teleport is already active. */
  start(
    destination: TeleportDestination,
    style: TeleportStyle,
    player: PlayerEntity,
    emitSound: (sound: SynthSoundRequest) => void,
  ): boolean {
    if (this.#active !== undefined) {
      return false;
    }
    const clamped = clampDestination(destination);
    if (style.departSound !== undefined) {
      emitSound(style.departSound);
    }
    if (style.transferTick === 0) {
      player.teleportTo(clamped.x, clamped.z, clamped.plane);
      applyAnim(player, style.arriveAnim);
      applySpotAnim(player, style.arriveSpotAnim);
      if (style.unlockTick > 0) {
        this.#active = { destination: clamped, style, elapsedTicks: -1 };
      }
      return true;
    }

    applyAnim(player, style.departAnim);
    applySpotAnim(player, style.departSpotAnim);
    this.#active = { destination: clamped, style, elapsedTicks: -1 };
    return true;
  }

  /** Advances an active teleport by one 600ms game tick, applying mid-stage, transfer, and unlock events. */
  tick(player: PlayerEntity): TeleportTickOutcome {
    const active = this.#active;
    if (active === undefined) {
      return { transferred: false };
    }
    active.elapsedTicks += 1;
    const { elapsedTicks, style, destination } = active;

    if (style.midTick !== undefined && elapsedTicks === style.midTick) {
      applyAnim(player, style.midAnim);
    }

    let transferred = false;
    if (style.transferTick > 0 && elapsedTicks === style.transferTick) {
      player.teleportTo(destination.x, destination.z, destination.plane);
      applyAnim(player, style.arriveAnim);
      applySpotAnim(player, style.arriveSpotAnim);
      transferred = true;
    }

    if (elapsedTicks >= style.unlockTick) {
      this.#active = undefined;
    }

    return { transferred };
  }
}
