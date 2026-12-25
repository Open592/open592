import { sql } from "kysely";
import type { Kysely } from "kysely";

import { computeCombatLevel, computeTotalLevel, serializePlayerSnapshot } from "@open592/protocol";
import type { PlayerSnapshot } from "@open592/protocol";

import type { AccountLeaseRecord, AccountLeasesTable, DatabaseSchema } from "./schema.ts";
import { generateUuidV7 } from "./security.ts";

/** Parameters for atomically acquiring an exclusive fenced account lease. */
export interface AcquireLeaseInput {
  /** Account UUIDv7 to lock. */
  readonly accountId: string;
  /** Numeric world id acquiring the session. */
  readonly worldId: number;
  /** Ephemeral process instance id of the acquiring world. */
  readonly worldInstanceId: string;
  /** Current timestamp in epoch milliseconds. */
  readonly nowMs: number;
  /** Lease TTL duration in milliseconds. */
  readonly ttlMs: number;
}

/** Result of an atomic lease acquisition attempt. */
export type AcquireLeaseOutcome =
  | {
      /** Lease acquired exclusively with incremented {@code leaseEpoch}. */
      readonly ok: true;
      /** Newly acquired lease row. */
      readonly lease: AccountLeaseRecord;
    }
  | {
      /** Account is already active on a live world. */
      readonly ok: false;
      /** Rejection category. */
      readonly reason: "ALREADY_ACTIVE";
      /** Conflicting active lease row. */
      readonly existing: AccountLeaseRecord;
    }
  | {
      /** Account is temporarily in a post-transfer or post-crash hop-block cooldown. */
      readonly ok: false;
      /** Rejection category. */
      readonly reason: "HOP_BLOCKED";
      /** Remaining hop-block duration in milliseconds. */
      readonly remainingMs: number;
    };

/** Parameters for committing a final fenced player snapshot and unlocking the lease. */
export interface ReleaseLeaseWithSaveInput {
  /** Account UUIDv7 being released. */
  readonly accountId: string;
  /** World id releasing the lease. */
  readonly worldId: number;
  /** Owning world instance id. */
  readonly worldInstanceId: string;
  /** Fencing epoch held by the world. */
  readonly leaseEpoch: number;
  /** Final save sequence number. */
  readonly saveSeq: number;
  /** Audit reason recorded in {@code player_save_history}. */
  readonly reason: string;
  /** Final immutable player state snapshot. */
  readonly snapshot: PlayerSnapshot;
  /** Current timestamp in epoch milliseconds. */
  readonly nowMs: number;
  /** Optional post-release hop-block duration in milliseconds (0 deletes the lease row). */
  readonly hopBlockMs?: number;
}

/** Active lease pair passed during periodic world heartbeat renewal. */
export interface LeaseRenewalItem {
  /** Account UUIDv7. */
  readonly accountId: string;
  /** Expected fencing epoch. */
  readonly leaseEpoch: number;
}

function mapLeaseRow(row: AccountLeasesTable): AccountLeaseRecord {
  return {
    accountId: row.account_id,
    worldId: row.world_id,
    worldInstanceId: row.world_instance_id,
    leaseEpoch: row.lease_epoch,
    acquiredAtMs: row.acquired_at_ms,
    expiresAtMs: row.expires_at_ms,
    hopBlockUntilMs: row.hop_block_until_ms,
  };
}

/** Kysely repository owning atomic distributed session leases and fencing epochs. */
export class LeaseRepository {
  readonly #db: Kysely<DatabaseSchema>;

  /** Creates a lease repository bound to a Kysely database instance. */
  constructor(db: Kysely<DatabaseSchema>) {
    this.#db = db;
  }

  /** Fetches the current lease row for {@code accountId}, if present. */
  async findByAccountId(accountId: string): Promise<AccountLeaseRecord | undefined> {
    const row = await this.#db
      .selectFrom("account_leases")
      .selectAll()
      .where("account_id", "=", accountId)
      .executeTakeFirst();
    return row === undefined ? undefined : mapLeaseRow(row);
  }

  /** Atomically acquires an exclusive lease using portable {@code ON CONFLICT ... WHERE ... RETURNING}. */
  async acquireLease(input: AcquireLeaseInput): Promise<AcquireLeaseOutcome> {
    const expiresAtMs = input.nowMs + input.ttlMs;

    const acquired = await this.#db
      .insertInto("account_leases")
      .values({
        account_id: input.accountId,
        world_id: input.worldId,
        world_instance_id: input.worldInstanceId,
        lease_epoch: 1,
        acquired_at_ms: input.nowMs,
        expires_at_ms: expiresAtMs,
        hop_block_until_ms: 0,
      })
      .onConflict((oc) =>
        oc
          .column("account_id")
          .doUpdateSet({
            world_id: input.worldId,
            world_instance_id: input.worldInstanceId,
            lease_epoch: sql<number>`account_leases.lease_epoch + 1`,
            acquired_at_ms: input.nowMs,
            expires_at_ms: expiresAtMs,
            hop_block_until_ms: 0,
          })
          .where("account_leases.expires_at_ms", "<=", input.nowMs)
          .where("account_leases.hop_block_until_ms", "<=", input.nowMs),
      )
      .returningAll()
      .executeTakeFirst();

    if (acquired !== undefined) {
      return { ok: true, lease: mapLeaseRow(acquired) };
    }

    const existing = await this.findByAccountId(input.accountId);
    if (existing === undefined) {
      return this.acquireLease(input);
    }
    if (existing.expiresAtMs > input.nowMs) {
      return { ok: false, reason: "ALREADY_ACTIVE", existing };
    }
    const remainingMs = Math.max(1, existing.hopBlockUntilMs - input.nowMs);
    return { ok: false, reason: "HOP_BLOCKED", remainingMs };
  }

  /** Renews TTL for all matching world leases and returns any account IDs whose leases were revoked. */
  async renewWorldLeases(
    worldId: number,
    worldInstanceId: string,
    items: readonly LeaseRenewalItem[],
    nextExpiresAtMs: number,
  ): Promise<readonly string[]> {
    if (items.length === 0) {
      return [];
    }
    const revoked: string[] = [];
    await this.#db.transaction().execute(async (tx) => {
      const results = await Promise.all(
        items.map((item) =>
          tx
            .updateTable("account_leases")
            .set({ expires_at_ms: nextExpiresAtMs })
            .where("account_id", "=", item.accountId)
            .where("world_id", "=", worldId)
            .where("world_instance_id", "=", worldInstanceId)
            .where("lease_epoch", "=", item.leaseEpoch)
            .executeTakeFirst()
            .then((result) => ({
              accountId: item.accountId,
              updated: Number(result.numUpdatedRows),
            })),
        ),
      );
      for (const entry of results) {
        if (entry.updated === 0) {
          revoked.push(entry.accountId);
        }
      }
    });
    return revoked;
  }

  /** Atomically persists a final fenced player snapshot, writes history, and releases the lease. */
  releaseLeaseWithSave(input: ReleaseLeaseWithSaveInput): Promise<boolean> {
    const hopBlockMs = input.hopBlockMs ?? 0;

    return this.#db.transaction().execute(async (tx) => {
      const ownedLease = await tx
        .selectFrom("account_leases")
        .select("lease_epoch")
        .where("account_id", "=", input.accountId)
        .where("world_id", "=", input.worldId)
        .where("world_instance_id", "=", input.worldInstanceId)
        .where("lease_epoch", "=", input.leaseEpoch)
        .executeTakeFirst();

      if (ownedLease === undefined) {
        return false;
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

      if (hopBlockMs > 0) {
        await tx
          .updateTable("account_leases")
          .set({
            expires_at_ms: input.nowMs,
            hop_block_until_ms: input.nowMs + hopBlockMs,
          })
          .where("account_id", "=", input.accountId)
          .where("lease_epoch", "=", input.leaseEpoch)
          .execute();
      } else {
        await tx
          .deleteFrom("account_leases")
          .where("account_id", "=", input.accountId)
          .where("lease_epoch", "=", input.leaseEpoch)
          .execute();
      }
      return true;
    });
  }

  /** Expires all active leases held by a crashed or evicted world instance and applies a hop-block window. */
  async evictWorldLeases(
    worldId: number,
    worldInstanceId: string,
    nowMs: number,
    hopBlockMs: number,
  ): Promise<number> {
    const result = await this.#db
      .updateTable("account_leases")
      .set({
        expires_at_ms: nowMs,
        hop_block_until_ms: nowMs + Math.max(0, hopBlockMs),
      })
      .where("world_id", "=", worldId)
      .where("world_instance_id", "=", worldInstanceId)
      .where("expires_at_ms", ">", nowMs)
      .executeTakeFirst();
    return Number(result.numUpdatedRows);
  }
}
