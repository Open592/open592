import type { Kysely } from "kysely";

import { AccountRepository } from "./accountRepository.ts";
import { createPostgresKysely, createSqliteKysely } from "./dialects.ts";
import type { PostgresStorageOptions, SqliteStorageOptions } from "./dialects.ts";
import { LeaseRepository } from "./leaseRepository.ts";
import { runStorageMigrations } from "./migrations.ts";
import { PlayerSaveRepository } from "./playerSaveRepository.ts";
import type { DatabaseSchema, StorageDialectKind } from "./schema.ts";

/** Unified SQL storage facade exposing identical repositories over SQLite and PostgreSQL. */
export class Open592Storage {
  /** Active database dialect kind ({@code "sqlite"} or {@code "postgres"}). */
  readonly dialect: StorageDialectKind;
  /** Persistent player account repository. */
  readonly accounts: AccountRepository;
  /** Distributed session lease and fencing repository. */
  readonly leases: LeaseRepository;
  /** Fenced player snapshot and history repository. */
  readonly saves: PlayerSaveRepository;
  readonly #db: Kysely<DatabaseSchema>;

  /** Wraps an initialized Kysely database instance with repositories and migration runner. */
  constructor(dialect: StorageDialectKind, db: Kysely<DatabaseSchema>) {
    this.dialect = dialect;
    this.#db = db;
    this.accounts = new AccountRepository(db);
    this.leases = new LeaseRepository(db);
    this.saves = new PlayerSaveRepository(db);
  }

  /** Applies all pending forward-only SQL schema migrations idempotently. */
  migrate(nowMs: number = Date.now()): Promise<readonly number[]> {
    return runStorageMigrations(this.#db, nowMs);
  }

  /** Releases database connections and closes the underlying SQLite file or Postgres pool. */
  close(): Promise<void> {
    return this.#db.destroy();
  }
}

/** Creates an {@link Open592Storage} instance backed by Node 26 built-in {@code node:sqlite}. */
export function createSqliteStorage(options?: SqliteStorageOptions): Open592Storage {
  return new Open592Storage("sqlite", createSqliteKysely(options ?? { filename: ":memory:" }));
}

/** Creates an {@link Open592Storage} instance backed by PostgreSQL ({@code pg.Pool}). */
export function createPostgresStorage(options: PostgresStorageOptions): Open592Storage {
  return new Open592Storage("postgres", createPostgresKysely(options));
}
