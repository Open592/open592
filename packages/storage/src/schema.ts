import type { PlayerSnapshot } from "@open592/protocol";

/** Supported SQL engine dialects for {@code @open592/storage}. */
export type StorageDialectKind = "sqlite" | "postgres";

/** Kysely table definition for {@code accounts}. */
export interface AccountsTable {
  /** Time-ordered UUIDv7 primary key. */
  id: string;
  /** Canonical lowercase Base37 username (unique). */
  username_normalized: string;
  /** Formatted display name shown in-game. */
  display_name: string;
  /** Serialized scrypt password hash. */
  password_hash: string;
  /** Account email address. */
  email: string;
  /** Birth year from account registration. */
  dob_year: number;
  /** Birth month from account registration. */
  dob_month: number;
  /** Birth day from account registration. */
  dob_day: number;
  /** Country code from account registration. */
  country_code: number;
  /** Marketing opt-in bitmask. */
  marketing_flags: number;
  /** Staff rights level (0 player, 1 pmod, 2 jmod). */
  rights: number;
  /** Player moderator tier byte (5..9 pmod levels). */
  player_mod_level: number;
  /** Under-13 indicator stored as portable integer (0 or 1). */
  is_under_13: number;
  /** Quickchat restriction flag stored as portable integer (0 or 1). */
  is_quickchat_restricted: number;
  /** Quickchat override flag stored as portable integer (0 or 1). */
  is_quickchat_override: number;
  /** Membership expiry epoch milliseconds (0 = non-member). */
  member_until_ms: number;
  /** Chat mute expiry epoch milliseconds (0 = not muted). */
  muted_until_ms: number;
  /** Account ban expiry epoch milliseconds (0 = not banned). */
  banned_until_ms: number;
  /** Creation timestamp in epoch milliseconds. */
  created_at_ms: number;
  /** Last update timestamp in epoch milliseconds. */
  updated_at_ms: number;
}

/** Kysely table definition for {@code account_leases}. */
export interface AccountLeasesTable {
  /** Foreign key referencing {@code accounts.id}. */
  account_id: string;
  /** Numeric world id currently owning the lease. */
  world_id: number;
  /** Ephemeral process instance id of the owning world. */
  world_instance_id: string;
  /** Monotonically increasing fencing epoch incremented on every lease acquisition. */
  lease_epoch: number;
  /** Timestamp in epoch milliseconds when the lease was acquired. */
  acquired_at_ms: number;
  /** Timestamp in epoch milliseconds when the lease expires if not renewed. */
  expires_at_ms: number;
  /** Timestamp in epoch milliseconds until which other worlds must return status 21 hop-block. */
  hop_block_until_ms: number;
}

/** Kysely table definition for {@code player_saves}. */
export interface PlayerSavesTable {
  /** Foreign key referencing {@code accounts.id}. */
  account_id: string;
  /** Snapshot payload format version. */
  schema_version: number;
  /** Strictly increasing save sequence counter. */
  save_seq: number;
  /** Lease epoch of the last fenced write. */
  lease_epoch: number;
  /** Last persisted absolute X coordinate. */
  coord_x: number;
  /** Last persisted absolute Z coordinate. */
  coord_z: number;
  /** Last persisted plane index (0..3). */
  plane: number;
  /** Last persisted run energy percentage (0..100). */
  run_energy: number;
  /** Cached total skill level for fast admin/leaderboard queries. */
  total_level: number;
  /** Cached combat level. */
  combat_level: number;
  /** Serialized JSON {@link PlayerSnapshot} payload. */
  payload_json: string;
  /** Save timestamp in epoch milliseconds. */
  saved_at_ms: number;
}

/** Kysely table definition for {@code player_save_history}. */
export interface PlayerSaveHistoryTable {
  /** Time-ordered UUIDv7 primary key. */
  id: string;
  /** Foreign key referencing {@code accounts.id}. */
  account_id: string;
  /** Save sequence number of this historical snapshot. */
  save_seq: number;
  /** Snapshot schema version. */
  schema_version: number;
  /** Trigger category ({@code checkpoint}, {@code event}, {@code logout}, {@code drain}). */
  reason: string;
  /** Serialized JSON {@link PlayerSnapshot} payload. */
  payload_json: string;
  /** Save timestamp in epoch milliseconds. */
  saved_at_ms: number;
}

/** Kysely table definition for {@code schema_migrations}. */
export interface SchemaMigrationsTable {
  /** Monotonic integer migration version. */
  version: number;
  /** Human-readable migration name. */
  name: string;
  /** Timestamp in epoch milliseconds when the migration was applied. */
  applied_at_ms: number;
}

/** Root Kysely database schema shared identically across SQLite and PostgreSQL. */
export interface DatabaseSchema {
  /** Persistent player accounts table. */
  accounts: AccountsTable;
  /** Active distributed session locks and fencing epochs. */
  account_leases: AccountLeasesTable;
  /** Authoritative latest player state snapshots. */
  player_saves: PlayerSavesTable;
  /** Rolling audit log of committed player checkpoints and logouts. */
  player_save_history: PlayerSaveHistoryTable;
  /** Applied schema migration registry. */
  schema_migrations: SchemaMigrationsTable;
}

/** Domain projection of a persisted account record. */
export interface AccountRecord {
  /** Time-ordered UUIDv7 account identifier. */
  readonly id: string;
  /** Canonical lowercase Base37 username. */
  readonly usernameNormalized: string;
  /** Formatted display name. */
  readonly displayName: string;
  /** Serialized scrypt password hash. */
  readonly passwordHash: string;
  /** Registered email address. */
  readonly email: string;
  /** Birth year. */
  readonly dobYear: number;
  /** Birth month. */
  readonly dobMonth: number;
  /** Birth day. */
  readonly dobDay: number;
  /** Country code. */
  readonly countryCode: number;
  /** Marketing opt-in bitmask. */
  readonly marketingFlags: number;
  /** Staff rights level (0..2). */
  readonly rights: number;
  /** Player moderator tier byte. */
  readonly playerModLevel: number;
  /** Under-13 flag. */
  readonly isUnder13: boolean;
  /** Quickchat restriction flag. */
  readonly isQuickChatRestricted: boolean;
  /** Quickchat override flag. */
  readonly isQuickChatOverride: boolean;
  /** Membership expiry epoch milliseconds. */
  readonly memberUntilMs: number;
  /** Mute expiry epoch milliseconds. */
  readonly mutedUntilMs: number;
  /** Ban expiry epoch milliseconds. */
  readonly bannedUntilMs: number;
  /** Account creation timestamp in epoch milliseconds. */
  readonly createdAtMs: number;
  /** Account last modification timestamp in epoch milliseconds. */
  readonly updatedAtMs: number;
}

/** Domain projection of an active or expired account session lease. */
export interface AccountLeaseRecord {
  /** Account UUIDv7. */
  readonly accountId: string;
  /** World id holding or last holding the lease. */
  readonly worldId: number;
  /** Owning world instance id. */
  readonly worldInstanceId: string;
  /** Monotonic fencing epoch. */
  readonly leaseEpoch: number;
  /** Lease acquisition timestamp in epoch milliseconds. */
  readonly acquiredAtMs: number;
  /** Lease expiry timestamp in epoch milliseconds. */
  readonly expiresAtMs: number;
  /** Cross-world hop-block deadline in epoch milliseconds. */
  readonly hopBlockUntilMs: number;
}

/** Domain projection of a persisted player state snapshot. */
export interface PlayerSaveRecord {
  /** Account UUIDv7. */
  readonly accountId: string;
  /** Strictly increasing save sequence counter. */
  readonly saveSeq: number;
  /** Last fenced lease epoch written. */
  readonly leaseEpoch: number;
  /** Deserialized player snapshot. */
  readonly snapshot: PlayerSnapshot;
  /** Save timestamp in epoch milliseconds. */
  readonly savedAtMs: number;
}

/** Domain projection of a historical player checkpoint entry. */
export interface PlayerSaveHistoryRecord {
  /** History entry UUIDv7. */
  readonly id: string;
  /** Account UUIDv7. */
  readonly accountId: string;
  /** Save sequence counter. */
  readonly saveSeq: number;
  /** Reason string recorded when saving. */
  readonly reason: string;
  /** Deserialized player snapshot. */
  readonly snapshot: PlayerSnapshot;
  /** Save timestamp in epoch milliseconds. */
  readonly savedAtMs: number;
}
