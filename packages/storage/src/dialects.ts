import { DatabaseSync } from "node:sqlite";
import type { SQLInputValue } from "node:sqlite";
import { Kysely, PostgresDialect, SqliteDialect } from "kysely";
import type { SqliteDatabase, SqliteStatement } from "kysely";
import { Pool, types } from "pg";
import type { PoolConfig } from "pg";

import type { DatabaseSchema } from "./schema.ts";

let pgTypeParserConfigured = false;

function ensurePgBigIntParser(): void {
  if (pgTypeParserConfigured) {
    return;
  }
  types.setTypeParser(types.builtins.INT8, Number);
  pgTypeParserConfigured = true;
}

function toSqliteBindValues(parameters: readonly unknown[]): SQLInputValue[] {
  const bound: SQLInputValue[] = [];
  for (const param of parameters) {
    if (
      param === null ||
      typeof param === "string" ||
      typeof param === "number" ||
      typeof param === "bigint" ||
      param instanceof Uint8Array
    ) {
      bound.push(param);
    } else if (typeof param === "boolean") {
      bound.push(param ? 1 : 0);
    } else if (param === undefined) {
      bound.push(null);
    } else {
      throw new TypeError(`Unsupported SQLite bind parameter type: ${typeof param}`);
    }
  }
  return bound;
}

class NodeSqliteAdapter implements SqliteDatabase {
  readonly #db: DatabaseSync;

  constructor(filename: string) {
    this.#db = new DatabaseSync(filename);
    this.#db.exec("PRAGMA foreign_keys = ON;");
    this.#db.exec("PRAGMA busy_timeout = 5000;");
    if (filename !== ":memory:") {
      this.#db.exec("PRAGMA journal_mode = WAL;");
    }
  }

  get inTransaction(): boolean {
    return this.#db.isTransaction;
  }

  close(): void {
    this.#db.close();
  }

  prepare(sqlText: string): SqliteStatement {
    const stmt = this.#db.prepare(sqlText);
    const isReader = stmt.columns().length > 0;
    return {
      reader: isReader,
      all(parameters: readonly unknown[]): unknown[] {
        return stmt.all(...toSqliteBindValues(parameters));
      },
      run(parameters: readonly unknown[]): {
        changes: number | bigint;
        lastInsertRowid: number | bigint;
      } {
        return stmt.run(...toSqliteBindValues(parameters));
      },
      iterate(parameters: readonly unknown[]): IterableIterator<unknown> {
        return stmt.iterate(...toSqliteBindValues(parameters));
      },
    };
  }
}

/** Configuration for creating an embedded SQLite Kysely instance via Node 26 {@code node:sqlite}. */
export interface SqliteStorageOptions {
  /** SQLite database file path, or {@code ":memory:"} for ephemeral in-memory storage. */
  readonly filename: string;
}

/** Configuration for creating a PostgreSQL Kysely instance via {@code pg.Pool}. */
export interface PostgresStorageOptions {
  /** PostgreSQL connection URI (e.g. {@code postgres://user:pass@localhost:5432/open592}). */
  readonly connectionString?: string;
  /** Optional raw {@code pg.PoolConfig} overrides (max pool size, SSL, timeouts). */
  readonly poolConfig?: PoolConfig;
}

/** Creates a Kysely instance backed by Node 26's built-in {@code node:sqlite} engine. */
export function createSqliteKysely(options: SqliteStorageOptions): Kysely<DatabaseSchema> {
  return new Kysely<DatabaseSchema>({
    dialect: new SqliteDialect({
      database: new NodeSqliteAdapter(options.filename),
    }),
  });
}

/** Creates a Kysely instance backed by a PostgreSQL {@code pg.Pool} with numeric BIGINT parsing. */
export function createPostgresKysely(options: PostgresStorageOptions): Kysely<DatabaseSchema> {
  ensurePgBigIntParser();
  const pool = new Pool({
    ...options.poolConfig,
    ...(options.connectionString === undefined
      ? {}
      : { connectionString: options.connectionString }),
  });
  return new Kysely<DatabaseSchema>({
    dialect: new PostgresDialect({ pool }),
  });
}
