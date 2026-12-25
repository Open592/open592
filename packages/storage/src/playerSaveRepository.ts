import type { Kysely } from "kysely";

import {
  computeCombatLevel,
  computeTotalLevel,
  deserializePlayerSnapshot,
  serializePlayerSnapshot,
} from "@open592/protocol";
import type { PlayerSnapshot } from "@open592/protocol";

import type { DatabaseSchema, PlayerSaveHistoryRecord, PlayerSaveRecord } from "./schema.ts";
import { generateUuidV7 } from "./security.ts";

/** Parameters for persisting an atomic fenced mid-session player checkpoint. */
export interface CheckpointSaveInput {
  /** Account UUIDv7 being checkpointed. */
  readonly accountId: string;
  /** Owning world id. */
  readonly worldId: number;
  /** Owning world instance id. */
  readonly worldInstanceId: string;
  /** Fencing epoch acquired on login. */
  readonly leaseEpoch: number;
  /** Monotonic per-account save sequence number. */
  readonly saveSeq: number;
  /** Trigger category recorded in {@code player_save_history}. */
  readonly reason: string;
  /** Immutable player snapshot payload. */
  readonly snapshot: PlayerSnapshot;
  /** Save timestamp in epoch milliseconds. */
  readonly nowMs: number;
  /** Whether to also append a row to {@code player_save_history} (defaults to {@code true}). */
  readonly recordHistory?: boolean;
}

/** Result of a fenced mid-session player checkpoint. */
export type CheckpointSaveOutcome =
  | {
      /** Checkpoint persisted atomically. */
      readonly ok: true;
      /** Persisted save sequence number. */
      readonly saveSeq: number;
    }
  | {
      /** Checkpoint rejected because the world no longer owns the active lease epoch. */
      readonly ok: false;
      /** Machine-readable rejection reason. */
      readonly reason: "STALE_LEASE";
    };

/** Kysely repository loading and checkpointing fenced player state snapshots. */
export class PlayerSaveRepository {
  readonly #db: Kysely<DatabaseSchema>;

  /** Creates a player save repository bound to a Kysely database instance. */
  constructor(db: Kysely<DatabaseSchema>) {
    this.#db = db;
  }

  /** Loads the authoritative {@link PlayerSaveRecord} for {@code accountId}. */
  async loadByAccountId(accountId: string): Promise<PlayerSaveRecord | undefined> {
    const row = await this.#db
      .selectFrom("player_saves")
      .selectAll()
      .where("account_id", "=", accountId)
      .executeTakeFirst();
    if (row === undefined) {
      return undefined;
    }
    return {
      accountId: row.account_id,
      saveSeq: row.save_seq,
      leaseEpoch: row.lease_epoch,
      snapshot: deserializePlayerSnapshot(row.payload_json),
      savedAtMs: row.saved_at_ms,
    };
  }

  /** Persists a player checkpoint iff {@code (worldId, worldInstanceId, leaseEpoch)} still owns the lease. */
  checkpointFenced(input: CheckpointSaveInput): Promise<CheckpointSaveOutcome> {
    const recordHistory = input.recordHistory ?? true;

    return this.#db.transaction().execute(async (tx) => {
      const lease = await tx
        .selectFrom("account_leases")
        .select("lease_epoch")
        .where("account_id", "=", input.accountId)
        .where("world_id", "=", input.worldId)
        .where("world_instance_id", "=", input.worldInstanceId)
        .where("lease_epoch", "=", input.leaseEpoch)
        .where("expires_at_ms", ">", input.nowMs)
        .executeTakeFirst();

      if (lease === undefined) {
        return { ok: false, reason: "STALE_LEASE" } as const;
      }

      const payloadJson = serializePlayerSnapshot(input.snapshot);
      await tx
        .updateTable("player_saves")
        .set({
          schema_version: input.snapshot.schemaVersion,
          save_seq: input.saveSeq,
          lease_epoch: input.leaseEpoch,
          coord_x: input.snapshot.x,
          coord_z: input.snapshot.z,
          plane: input.snapshot.plane,
          run_energy: input.snapshot.runEnergy,
          total_level: computeTotalLevel(input.snapshot.skills),
          combat_level: computeCombatLevel(input.snapshot.skills),
          payload_json: payloadJson,
          saved_at_ms: input.nowMs,
        })
        .where("account_id", "=", input.accountId)
        .execute();

      if (recordHistory) {
        await tx
          .insertInto("player_save_history")
          .values({
            id: generateUuidV7(input.nowMs),
            account_id: input.accountId,
            save_seq: input.saveSeq,
            schema_version: input.snapshot.schemaVersion,
            reason: input.reason,
            payload_json: payloadJson,
            saved_at_ms: input.nowMs,
          })
          .execute();
      }

      return { ok: true, saveSeq: input.saveSeq } as const;
    });
  }

  /** Lists the most recent historical checkpoints for {@code accountId} in descending order. */
  async listHistory(accountId: string, limit = 10): Promise<readonly PlayerSaveHistoryRecord[]> {
    const rows = await this.#db
      .selectFrom("player_save_history")
      .selectAll()
      .where("account_id", "=", accountId)
      .orderBy("save_seq", "desc")
      .orderBy("saved_at_ms", "desc")
      .limit(Math.max(1, limit))
      .execute();

    return rows.map((row) => ({
      id: row.id,
      accountId: row.account_id,
      saveSeq: row.save_seq,
      reason: row.reason,
      snapshot: deserializePlayerSnapshot(row.payload_json),
      savedAtMs: row.saved_at_ms,
    }));
  }
}
