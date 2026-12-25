import type { CoordinatorClient, SessionReleaseReason } from "@open592/coordinator-api";
import type { Logger } from "@open592/logging";
import type { WorldMetadata } from "@open592/protocol";

import type { GameSession } from "../world/gameSession.ts";
import type { WorldState } from "../world/worldState.ts";

/** Off-tick coordinator handling fenced periodic checkpoints and idempotent logout/drain releases. */
export class SessionCheckpointManager {
  readonly #metadata: WorldMetadata;
  readonly #coordinator: CoordinatorClient;
  readonly #world: WorldState;
  readonly #logger: Logger;
  readonly #inFlightReleases = new Map<GameSession, Promise<void>>();

  /** Creates a checkpoint manager bound to a world's metadata, state, and Coordinator client. */
  constructor(
    metadata: WorldMetadata,
    coordinator: CoordinatorClient,
    world: WorldState,
    logger: Logger,
  ) {
    this.#metadata = metadata;
    this.#coordinator = coordinator;
    this.#world = world;
    this.#logger = logger;
  }

  /** Persists a final fenced snapshot and unlocks the Coordinator lease for {@code session}. */
  releaseSession(session: GameSession, reason: SessionReleaseReason): Promise<void> {
    const existing = this.#inFlightReleases.get(session);
    if (existing !== undefined) {
      return existing;
    }
    const accountId = session.accountId;
    if (accountId === undefined || session.leaseEpoch <= 0) {
      return Promise.resolve();
    }

    const releasePromise = this.#coordinator
      .releasePlayerSession({
        worldId: this.#metadata.worldId,
        instanceId: this.#metadata.instanceId,
        accountId,
        leaseEpoch: session.leaseEpoch,
        saveSeq: session.nextSaveSeq(),
        reason,
        snapshot: session.captureSnapshot(),
      })
      .then((result) => {
        if (!result.ok) {
          this.#logger.warn("world.release_stale", "Coordinator rejected stale session release.", {
            account_id: accountId,
            lease_epoch: session.leaseEpoch,
            reason: result.reason,
          });
        }
      })
      .catch((error: unknown) => {
        this.#logger.error(
          "world.release_failed",
          "Failed to persist player session during release.",
          error,
          { account_id: accountId, lease_epoch: session.leaseEpoch },
        );
      })
      .finally(() => {
        this.#inFlightReleases.delete(session);
      });

    this.#inFlightReleases.set(session, releasePromise);
    return releasePromise;
  }

  /** Schedules off-tick periodic checkpoints for all leased sessions, self-fencing any stale leases. */
  schedulePeriodicCheckpoints(): void {
    for (const session of this.#world.sessions()) {
      const accountId = session.accountId;
      if (accountId === undefined || session.leaseEpoch <= 0) {
        continue;
      }
      void this.#coordinator
        .checkpointPlayer({
          worldId: this.#metadata.worldId,
          instanceId: this.#metadata.instanceId,
          accountId,
          leaseEpoch: session.leaseEpoch,
          saveSeq: session.nextSaveSeq(),
          reason: "checkpoint",
          snapshot: session.captureSnapshot(),
        })
        .then((result) => {
          if (!result.ok && result.reason === "STALE_LEASE") {
            this.#logger.warn(
              "world.checkpoint_stale",
              "Dropping local session after STALE_LEASE checkpoint rejection.",
              { account_id: accountId, lease_epoch: session.leaseEpoch },
            );
            session.forceDisconnect(false);
          }
        })
        .catch((error: unknown) => {
          this.#logger.warn("world.checkpoint_failed", "Periodic checkpoint RPC failed.", {
            account_id: accountId,
            reason: error instanceof Error ? error.message : String(error),
          });
        });
    }
  }

  /** Flushes every active session cleanly via {@code drain} releases and awaits all in-flight saves. */
  async flushAllSessions(): Promise<void> {
    const active = this.#world.sessions();
    await Promise.all(
      active.map(async (session) => {
        await this.releaseSession(session, "drain");
        session.forceDisconnect(true);
      }),
    );
    await Promise.all(this.#inFlightReleases.values());
    this.#world.clearSessions();
  }
}
