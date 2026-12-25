import type { Kysely } from "kysely";

import type { DatabaseSchema } from "./schema.ts";

interface MigrationDefinition {
  readonly version: number;
  readonly name: string;
  readonly up: (db: Kysely<DatabaseSchema>) => Promise<void>;
}

const MIGRATIONS: readonly MigrationDefinition[] = [
  {
    version: 1,
    name: "initial_accounts_leases_and_saves",
    async up(db: Kysely<DatabaseSchema>): Promise<void> {
      await db.schema
        .createTable("accounts")
        .ifNotExists()
        .addColumn("id", "text", (col) => col.primaryKey())
        .addColumn("username_normalized", "text", (col) => col.notNull().unique())
        .addColumn("display_name", "text", (col) => col.notNull())
        .addColumn("password_hash", "text", (col) => col.notNull())
        .addColumn("email", "text", (col) => col.notNull())
        .addColumn("dob_year", "integer", (col) => col.notNull())
        .addColumn("dob_month", "integer", (col) => col.notNull())
        .addColumn("dob_day", "integer", (col) => col.notNull())
        .addColumn("country_code", "integer", (col) => col.notNull())
        .addColumn("marketing_flags", "integer", (col) => col.notNull())
        .addColumn("rights", "integer", (col) => col.notNull())
        .addColumn("player_mod_level", "integer", (col) => col.notNull())
        .addColumn("is_under_13", "integer", (col) => col.notNull())
        .addColumn("is_quickchat_restricted", "integer", (col) => col.notNull())
        .addColumn("is_quickchat_override", "integer", (col) => col.notNull())
        .addColumn("member_until_ms", "bigint", (col) => col.notNull())
        .addColumn("muted_until_ms", "bigint", (col) => col.notNull())
        .addColumn("banned_until_ms", "bigint", (col) => col.notNull())
        .addColumn("created_at_ms", "bigint", (col) => col.notNull())
        .addColumn("updated_at_ms", "bigint", (col) => col.notNull())
        .execute();

      await db.schema
        .createTable("account_leases")
        .ifNotExists()
        .addColumn("account_id", "text", (col) =>
          col.primaryKey().references("accounts.id").onDelete("cascade"),
        )
        .addColumn("world_id", "integer", (col) => col.notNull())
        .addColumn("world_instance_id", "text", (col) => col.notNull())
        .addColumn("lease_epoch", "bigint", (col) => col.notNull())
        .addColumn("acquired_at_ms", "bigint", (col) => col.notNull())
        .addColumn("expires_at_ms", "bigint", (col) => col.notNull())
        .addColumn("hop_block_until_ms", "bigint", (col) => col.notNull())
        .execute();

      await db.schema
        .createIndex("idx_account_leases_world_instance")
        .ifNotExists()
        .on("account_leases")
        .columns(["world_id", "world_instance_id"])
        .execute();

      await db.schema
        .createTable("player_saves")
        .ifNotExists()
        .addColumn("account_id", "text", (col) =>
          col.primaryKey().references("accounts.id").onDelete("cascade"),
        )
        .addColumn("schema_version", "integer", (col) => col.notNull())
        .addColumn("save_seq", "bigint", (col) => col.notNull())
        .addColumn("lease_epoch", "bigint", (col) => col.notNull())
        .addColumn("coord_x", "integer", (col) => col.notNull())
        .addColumn("coord_z", "integer", (col) => col.notNull())
        .addColumn("plane", "integer", (col) => col.notNull())
        .addColumn("run_energy", "integer", (col) => col.notNull())
        .addColumn("total_level", "integer", (col) => col.notNull())
        .addColumn("combat_level", "integer", (col) => col.notNull())
        .addColumn("payload_json", "text", (col) => col.notNull())
        .addColumn("saved_at_ms", "bigint", (col) => col.notNull())
        .execute();

      await db.schema
        .createTable("player_save_history")
        .ifNotExists()
        .addColumn("id", "text", (col) => col.primaryKey())
        .addColumn("account_id", "text", (col) =>
          col.notNull().references("accounts.id").onDelete("cascade"),
        )
        .addColumn("save_seq", "bigint", (col) => col.notNull())
        .addColumn("schema_version", "integer", (col) => col.notNull())
        .addColumn("reason", "text", (col) => col.notNull())
        .addColumn("payload_json", "text", (col) => col.notNull())
        .addColumn("saved_at_ms", "bigint", (col) => col.notNull())
        .execute();

      await db.schema
        .createIndex("idx_player_save_history_account_seq")
        .ifNotExists()
        .on("player_save_history")
        .columns(["account_id", "save_seq"])
        .execute();
    },
  },
];

/** Applies all pending forward-only schema migrations idempotently on SQLite or PostgreSQL. */
export async function runStorageMigrations(
  db: Kysely<DatabaseSchema>,
  nowMs: number = Date.now(),
): Promise<readonly number[]> {
  await db.schema
    .createTable("schema_migrations")
    .ifNotExists()
    .addColumn("version", "integer", (col) => col.primaryKey())
    .addColumn("name", "text", (col) => col.notNull())
    .addColumn("applied_at_ms", "bigint", (col) => col.notNull())
    .execute();

  const appliedRows = await db
    .selectFrom("schema_migrations")
    .select("version")
    .orderBy("version", "asc")
    .execute();
  const appliedVersions = new Set<number>(appliedRows.map((row) => row.version));
  const pending = MIGRATIONS.filter((migration) => !appliedVersions.has(migration.version));
  const newlyApplied: number[] = [];

  const applySequential = async (index: number): Promise<void> => {
    const migration = pending[index];
    if (migration === undefined) {
      return;
    }
    await db.transaction().execute(async (tx) => {
      await migration.up(tx);
      await tx
        .insertInto("schema_migrations")
        .values({
          version: migration.version,
          name: migration.name,
          applied_at_ms: nowMs,
        })
        .execute();
    });
    newlyApplied.push(migration.version);
    await applySequential(index + 1);
  };

  await applySequential(0);
  return newlyApplied;
}
