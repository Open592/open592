import {
  GPI_MASKS,
  PLAYER_SNAPSHOT_SCHEMA_VERSION,
  SKILL_NAMES,
  xpForLevel,
} from "@open592/protocol";
import type { PlayerPrivileges, PlayerSnapshot, SkillStat } from "@open592/protocol";

import { createCoord } from "./coord.ts";
import type { Coord } from "./coord.ts";
import { MOVE_TYPE } from "./playerAppearance.ts";
import type { PendingAnim, PendingSpotAnim, PlayerAppearance } from "./playerAppearance.ts";
import type { PlayerEffect } from "./playerEvents.ts";
import type { InitialPlayerState, PlayerState } from "./playerState.ts";
import type { SymbolRef, SymbolRegistry } from "./symbols.ts";

/** Standard varp controlling persistent player run mode toggle. */
export const ENGINE_VARP_RUN_MODE = 173;

/** Optional spot-animation placement parameters for {@link Player.spotAnim}. */
export interface SpotAnimOptions {
  /** Vertical height offset above ground in client units (defaults to 0). */
  readonly height?: number;
  /** Start delay in 20ms client cycles (defaults to 0). */
  readonly delay?: number;
  /** Packed rotation/flags byte (defaults to 0). */
  readonly rotation?: number;
  /** Attachment slot ({@code 1} or {@code 2}, defaults to 1). */
  readonly slot?: 1 | 2;
}

/** Optional Archive 4 synth sound playback parameters for {@link Player.playSound}. */
export interface SynthSoundOptions {
  /** Repeat count (defaults to 1). */
  readonly loops?: number;
  /** Start delay in 20ms client cycles (defaults to 0). */
  readonly delayCycles?: number;
  /** Output volume ({@code 0..255}, defaults to 255). */
  readonly volume?: number;
}

/** Construction parameters for a headless or session-backed domain {@link Player}. */
export interface PlayerOptions {
  /** Player slot index in {@code 1..2047}. */
  readonly index: number;
  /** Display username. */
  readonly username: string;
  /** Optional persistent Coordinator account UUIDv7. */
  readonly accountId?: string;
  /** Starting coordinate. */
  readonly coord: Coord;
  /** Initial visual appearance. */
  readonly appearance: PlayerAppearance;
  /** Staff rights and moderator privilege facade. */
  readonly privileges?: PlayerPrivileges;
  /** Optional initial skills, vars, run energy, and weight (defaults to fresh level-1 state). */
  readonly initialState?: InitialPlayerState;
  /** Optional shared {@link SymbolRegistry} for resolving symbolic anim/spotanim/sound names. */
  readonly symbols?: SymbolRegistry;
}

/** Creates a default level-1 (Hitpoints 10) {@link InitialPlayerState} for fresh or test players. */
export function createDefaultInitialState(): InitialPlayerState {
  const skills: SkillStat[] = SKILL_NAMES.map((_name, id) => {
    const level = id === 3 ? 10 : 1;
    return { id, level, experience: xpForLevel(level) };
  });
  return {
    skills,
    varps: new Map<number, number>([[ENGINE_VARP_RUN_MODE, 0]]),
    varbits: new Map<number, number>(),
    runEnergy: 100,
    weight: 0,
  };
}

/** Minimal GPI visual-flag surface inspected by {@link computePlayerExtendedMask}. */
export interface PlayerSyncFlags {
  /** Whether position jumped and must encode as GPI type 3 teleport. */
  readonly teleported: boolean;
  /** Whether to emit the {@code 0x20} appearance block on the next GPI tick. */
  readonly pendingAppearance: boolean;
  /** Optional 14-bit facing yaw for mask {@code 0x40}. */
  readonly pendingFaceDirection: number | undefined;
  /** Optional overhead chat line for mask {@code 0x400}. */
  readonly pendingSay: string | undefined;
  /** Optional animation sequence payload for mask {@code 0x8}. */
  readonly pendingAnim: PendingAnim | undefined;
  /** Optional primary spot-animation payload for mask {@code 0x1000}. */
  readonly pendingSpotAnim1: PendingSpotAnim | undefined;
  /** Optional secondary spot-animation payload for mask {@code 0x40000}. */
  readonly pendingSpotAnim2: PendingSpotAnim | undefined;
  /** Persistent movement interpolation speed for mask {@code 0x1}. */
  readonly pendingMoveType: number | undefined;
  /** Single-tick temporary movement speed override for mask {@code 0x200}. */
  readonly pendingTempMoveType: number | undefined;
}

/** Computes the active GPI extended-update bitmask from pending per-tick visual flags. */
export function computePlayerExtendedMask(flags: PlayerSyncFlags): number {
  let mask = 0;
  if (flags.pendingFaceDirection !== undefined) {
    mask |= GPI_MASKS.FACE_DIRECTION;
  }
  if (flags.pendingSay !== undefined) {
    mask |= GPI_MASKS.SAY;
  }
  if (flags.pendingSpotAnim2 !== undefined) {
    mask |= GPI_MASKS.SPOTANIM_2;
  }
  if (flags.pendingMoveType !== undefined) {
    mask |= GPI_MASKS.MOVE_TYPE;
  }
  if (flags.pendingSpotAnim1 !== undefined) {
    mask |= GPI_MASKS.SPOTANIM_1;
  }
  if (flags.pendingAnim !== undefined) {
    mask |= GPI_MASKS.ANIM;
  }
  if (flags.pendingTempMoveType !== undefined || flags.teleported) {
    mask |= GPI_MASKS.TEMP_MOVE_TYPE;
  }
  if (flags.pendingAppearance) {
    mask |= GPI_MASKS.APPEARANCE;
  }
  return mask;
}

/** Mutable GPI synchronization fields reset at the end of every tick by {@link resetPlayerTickFlags}. */
export interface MutablePlayerSyncFlags {
  /** Pending movement delta taken during the current tick. */
  step: readonly [number, number] | undefined;
  /** Whether the pending {@link step} encodes as a 4-bit run direction. */
  running: boolean;
  /** Whether position jumped and must encode as GPI type 3 teleport. */
  teleported: boolean;
  /** Whether to emit the {@code 0x20} appearance block on the next GPI tick. */
  pendingAppearance: boolean;
  /** Optional 14-bit facing yaw for mask {@code 0x40}. */
  pendingFaceDirection: number | undefined;
  /** Optional overhead chat line for mask {@code 0x400}. */
  pendingSay: string | undefined;
  /** Optional animation sequence payload for mask {@code 0x8}. */
  pendingAnim: PendingAnim | undefined;
  /** Optional primary spot-animation payload for mask {@code 0x1000}. */
  pendingSpotAnim1: PendingSpotAnim | undefined;
  /** Optional secondary spot-animation payload for mask {@code 0x40000}. */
  pendingSpotAnim2: PendingSpotAnim | undefined;
  /** Persistent movement interpolation speed for mask {@code 0x1}. */
  pendingMoveType: number | undefined;
  /** Single-tick temporary movement speed override for mask {@code 0x200}. */
  pendingTempMoveType: number | undefined;
}

/** Mutable coordinate + sync surface mutated by {@link applyPlayerTelejump} and {@link applyPlayerTeleport}. */
export interface MutableTeleportTarget extends MutablePlayerSyncFlags {
  /** Absolute X coordinate. */
  x: number;
  /** Absolute Z coordinate. */
  z: number;
  /** Height plane index ({@code 0..3}). */
  plane: number;
  /** Cancels active waypoints and emits minimap-flag reset when needed. */
  stopMovement(): void;
}

/** Applies an atomic GPI type-3 jump ({@code p_telejump}) to {@code target}. */
export function applyPlayerTelejump(target: MutableTeleportTarget, dest: Coord): void {
  const clamped = createCoord(dest.x, dest.z, dest.plane);
  target.stopMovement();
  target.x = clamped.x;
  target.z = clamped.z;
  target.plane = clamped.plane;
  target.step = undefined;
  target.running = false;
  target.teleported = true;
  target.pendingTempMoveType = MOVE_TYPE.TELEPORT;
}

/** Applies a smooth 1-tile step on the same plane, or atomic {@link applyPlayerTelejump} ({@code p_teleport}). */
export function applyPlayerTeleport(target: MutableTeleportTarget, dest: Coord): void {
  const clamped = createCoord(dest.x, dest.z, dest.plane);
  const dx = clamped.x - target.x;
  const dz = clamped.z - target.z;
  if (
    clamped.plane === target.plane &&
    Math.abs(dx) <= 1 &&
    Math.abs(dz) <= 1 &&
    (dx !== 0 || dz !== 0)
  ) {
    target.stopMovement();
    target.x = clamped.x;
    target.z = clamped.z;
    target.step = [dx, dz];
    target.running = false;
    target.pendingMoveType = MOVE_TYPE.WALK;
    return;
  }
  applyPlayerTelejump(target, clamped);
}

/** Clears all per-tick movement and GPI extended-update flags after Phase 4 synchronization. */
export function resetPlayerTickFlags(flags: MutablePlayerSyncFlags): void {
  flags.step = undefined;
  flags.running = false;
  flags.teleported = false;
  flags.pendingAppearance = false;
  flags.pendingFaceDirection = undefined;
  flags.pendingSay = undefined;
  flags.pendingAnim = undefined;
  flags.pendingSpotAnim1 = undefined;
  flags.pendingSpotAnim2 = undefined;
  flags.pendingMoveType = undefined;
  flags.pendingTempMoveType = undefined;
}

/** Resolves {@code spot} and writes a {@link PendingSpotAnim} into slot 1 or 2 of {@code flags}. */
export function applyPlayerSpotAnim(
  flags: MutablePlayerSyncFlags,
  symbols: SymbolRegistry,
  spot: SymbolRef,
  opts: SpotAnimOptions = {},
): void {
  const payload: PendingSpotAnim = {
    id: symbols.resolve("spotanim", spot),
    height: opts.height ?? 0,
    delay: opts.delay ?? 0,
    rotation: opts.rotation ?? 0,
  };
  if (opts.slot === 2) {
    flags.pendingSpotAnim2 = payload;
  } else {
    flags.pendingSpotAnim1 = payload;
  }
}

/** Builds a resolved Archive 4 {@code sound} {@link PlayerEffect}. */
export function buildSoundEffect(
  symbols: SymbolRegistry,
  sound: SymbolRef,
  opts: SynthSoundOptions = {},
): PlayerEffect {
  return {
    kind: "sound",
    id: symbols.resolve("sound", sound),
    loops: opts.loops ?? 1,
    delayCycles: opts.delayCycles ?? 0,
    volume: opts.volume ?? 255,
  };
}

/** Builds a {@code stat} {@link PlayerEffect} from a mutated {@link SkillStat}. */
export function buildStatEffect(stat: SkillStat): PlayerEffect {
  return { kind: "stat", skillId: stat.id, level: stat.level, experience: stat.experience };
}

/** Captures an immutable persistence {@link PlayerSnapshot} from a player's live domain state. */
export function captureDomainPlayerSnapshot(
  coord: Coord,
  appearance: PlayerAppearance,
  state: PlayerState,
  runMode: boolean,
): PlayerSnapshot {
  const varps = new Map<number, number>([...state.varps, [ENGINE_VARP_RUN_MODE, runMode ? 1 : 0]]);
  return {
    schemaVersion: PLAYER_SNAPSHOT_SCHEMA_VERSION,
    x: coord.x,
    z: coord.z,
    plane: coord.plane,
    appearance: {
      female: appearance.female,
      bas: appearance.bas,
      body: [...appearance.body.entries()],
      colours: [
        appearance.colours[0],
        appearance.colours[1],
        appearance.colours[2],
        appearance.colours[3],
        appearance.colours[4],
      ],
    },
    skills: state.skills.map((skill) => ({ ...skill })),
    runEnergy: state.runEnergy,
    weight: state.weight,
    varps: [...varps.entries()],
    varbits: [...state.varbits.entries()],
  };
}
