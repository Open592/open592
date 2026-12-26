import type { ClipMap } from "./collisionMap.ts";
import { canStep, findPath } from "./pathfinder.ts";
import type { TilePoint } from "./pathfinder.ts";
import { MOVE_TYPE, runDirectionCode } from "./playerAppearance.ts";
import type { PlayerEntity } from "./playerAppearance.ts";

/** Result of advancing a player's queued path by one 600ms tick. */
export interface StepOutcome {
  /** True when the path ended or aborted and the client's minimap flag should be cleared. */
  readonly clearMinimapFlag: boolean;
}

/** Manages queued corner waypoints and per-tick walk/run collision stepping for a {@link PlayerEntity}. */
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
    player: PlayerEntity,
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

    const route = findPath(clip, player.plane, player.x, player.z, targetX, targetZ);
    if (route.waypoints.length === 0) {
      return undefined;
    }
    this.#waypoints.push(...route.waypoints);
    return route.waypoints.at(-1);
  }

  /** Advances {@code player} one tile (walk) or two tiles (run), validating every step against {@code clip}. */
  stepTick(player: PlayerEntity, clip: ClipMap | undefined): StepOutcome {
    const first = this.#nextDelta(player);
    if (first === undefined) {
      return { clearMinimapFlag: false };
    }
    if (!this.#tryCommitStep(player, clip, first[0], first[1])) {
      return { clearMinimapFlag: true };
    }

    player.step = first;
    player.pendingMoveType = MOVE_TYPE.WALK;

    if (!this.#running) {
      return { clearMinimapFlag: this.#waypoints.length === 0 };
    }

    const second = this.#nextDelta(player);
    if (second === undefined) {
      return { clearMinimapFlag: this.#waypoints.length === 0 };
    }

    const combinedDx = first[0] + second[0];
    const combinedDz = first[1] + second[1];
    if (runDirectionCode(combinedDx, combinedDz) === undefined) {
      return { clearMinimapFlag: false };
    }
    if (!this.#tryCommitStep(player, clip, second[0], second[1])) {
      return { clearMinimapFlag: true };
    }

    player.step = [combinedDx, combinedDz];
    player.running = true;
    player.pendingMoveType = MOVE_TYPE.RUN;
    return { clearMinimapFlag: this.#waypoints.length === 0 };
  }

  #nextDelta(player: PlayerEntity): readonly [number, number] | undefined {
    while (this.#waypoints.length > 0) {
      const head = this.#waypoints[0];
      if (head === undefined) {
        return undefined;
      }
      const dx = Math.sign(head.x - player.x);
      const dz = Math.sign(head.z - player.z);
      if (dx !== 0 || dz !== 0) {
        return [dx, dz];
      }
      this.#waypoints.shift();
    }
    return undefined;
  }

  #tryCommitStep(player: PlayerEntity, clip: ClipMap | undefined, dx: number, dz: number): boolean {
    if (clip !== undefined && !canStep(clip, player.plane, player.x, player.z, dx, dz)) {
      this.#waypoints.length = 0;
      return false;
    }
    player.x += dx;
    player.z += dz;
    const head = this.#waypoints[0];
    if (head !== undefined && head.x === player.x && head.z === player.z) {
      this.#waypoints.shift();
    }
    return true;
  }
}
