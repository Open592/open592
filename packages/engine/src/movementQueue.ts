import type { ClipMap } from "./collisionMap.ts";
import { canStep, findPath } from "./pathfinder.ts";
import type { TilePoint } from "./pathfinder.ts";
import { MOVE_TYPE, runDirectionCode } from "./playerAppearance.ts";

/** Minimal mutable position and movement-flag surface required by {@link MovementQueue}. */
export interface MovableEntity {
  /** Absolute X coordinate. */
  x: number;
  /** Absolute Z coordinate. */
  z: number;
  /** Height plane index ({@code 0..3}). */
  plane: number;
  /** Pending movement delta taken during the current tick. */
  step: readonly [number, number] | undefined;
  /** Whether the pending {@link step} should encode as a 4-bit run direction. */
  running: boolean;
  /** Persistent movement interpolation speed for GPI mask {@code 0x1}. */
  pendingMoveType: number | undefined;
}

/** Result of advancing a player's queued path by one 600ms tick. */
export interface StepOutcome {
  /** True when the path ended or aborted and the client's minimap flag should be cleared. */
  readonly clearMinimapFlag: boolean;
}

/** Manages queued corner waypoints and per-tick walk/run collision stepping for a {@link MovableEntity}. */
export class MovementQueue {
  readonly #waypoints: TilePoint[] = [];
  #runMode: boolean;
  #running: boolean;

  /** Initializes a movement queue with the player's starting persistent {@code runMode}. */
  constructor(initialRunMode: boolean) {
    this.#runMode = initialRunMode;
    this.#running = initialRunMode;
  }

  /** Persistent run mode controlled by the run orb ({@code varp 173}). */
  get runMode(): boolean {
    return this.#runMode;
  }

  /** Number of remaining corner waypoints queued. */
  get length(): number {
    return this.#waypoints.length;
  }

  /** Final queued destination tile, or {@code undefined} when no route is active. */
  get destination(): TilePoint | undefined {
    return this.#waypoints.at(-1);
  }

  /** Cancels any active queued movement route. */
  clear(): void {
    this.#waypoints.length = 0;
  }

  /** Flips persistent run mode and applies it to any active journey. */
  toggleRunMode(): boolean {
    this.#runMode = !this.#runMode;
    this.#running = this.#runMode;
    return this.#runMode;
  }

  /** Replaces the queued route toward {@code (targetX, targetZ)} and returns the final destination tile. */
  routeTo(
    entity: MovableEntity,
    clip: ClipMap | undefined,
    targetX: number,
    targetZ: number,
    ctrlRun: boolean,
  ): TilePoint | undefined {
    this.#running = this.#runMode || ctrlRun;
    this.#waypoints.length = 0;

    if (clip === undefined) {
      const target: TilePoint = { x: targetX, z: targetZ };
      this.#waypoints.push(target);
      return target;
    }

    const route = findPath(clip, entity.plane, entity.x, entity.z, targetX, targetZ);
    if (route.waypoints.length === 0) {
      return undefined;
    }
    this.#waypoints.push(...route.waypoints);
    return route.waypoints.at(-1);
  }

  /** Advances {@code entity} one tile (walk) or two tiles (run), validating every step against {@code clip}. */
  stepTick(entity: MovableEntity, clip: ClipMap | undefined): StepOutcome {
    const first = this.#nextDelta(entity);
    if (first === undefined) {
      return { clearMinimapFlag: false };
    }
    if (!this.#tryCommitStep(entity, clip, first[0], first[1])) {
      return { clearMinimapFlag: true };
    }

    entity.step = first;
    entity.pendingMoveType = MOVE_TYPE.WALK;

    if (!this.#running) {
      return { clearMinimapFlag: this.#waypoints.length === 0 };
    }

    const second = this.#nextDelta(entity);
    if (second === undefined) {
      return { clearMinimapFlag: this.#waypoints.length === 0 };
    }

    const combinedDx = first[0] + second[0];
    const combinedDz = first[1] + second[1];
    if (runDirectionCode(combinedDx, combinedDz) === undefined) {
      return { clearMinimapFlag: false };
    }
    if (!this.#tryCommitStep(entity, clip, second[0], second[1])) {
      return { clearMinimapFlag: true };
    }

    entity.step = [combinedDx, combinedDz];
    entity.running = true;
    entity.pendingMoveType = MOVE_TYPE.RUN;
    return { clearMinimapFlag: this.#waypoints.length === 0 };
  }

  #nextDelta(entity: MovableEntity): readonly [number, number] | undefined {
    while (this.#waypoints.length > 0) {
      const head = this.#waypoints[0];
      if (head === undefined) {
        return undefined;
      }
      const dx = Math.sign(head.x - entity.x);
      const dz = Math.sign(head.z - entity.z);
      if (dx !== 0 || dz !== 0) {
        return [dx, dz];
      }
      this.#waypoints.shift();
    }
    return undefined;
  }

  #tryCommitStep(
    entity: MovableEntity,
    clip: ClipMap | undefined,
    dx: number,
    dz: number,
  ): boolean {
    if (clip !== undefined && !canStep(clip, entity.plane, entity.x, entity.z, dx, dz)) {
      this.#waypoints.length = 0;
      return false;
    }
    entity.x += dx;
    entity.z += dz;
    const head = this.#waypoints[0];
    if (head !== undefined && head.x === entity.x && head.z === entity.z) {
      this.#waypoints.shift();
    }
    return true;
  }
}
