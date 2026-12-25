import type { Kysely } from "kysely";

import {
  computeCombatLevel,
  computeTotalLevel,
  createDefaultPlayerSnapshot,
  formatDisplayName,
  normalizeUsername,
  serializePlayerSnapshot,
} from "@open592/protocol";
import type { PlayerSnapshot } from "@open592/protocol";

import type { AccountRecord, AccountsTable, DatabaseSchema } from "./schema.ts";
import { generateUuidV7, hashPassword } from "./security.ts";

/** Input parameters for provisioning a new player account and its initial save. */
export interface CreateAccountInput {
  /** Requested login username (canonicalized via Jagex Base37). */
  readonly username: string;
  /** Plaintext password (hashed with scrypt prior to storage). */
  readonly password: string;
  /** Optional email address. */
  readonly email?: string;
  /** Birth year (defaults to 2000 for dev auto-created accounts). */
  readonly dobYear?: number;
  /** Birth month (defaults to 1). */
  readonly dobMonth?: number;
  /** Birth day (defaults to 1). */
  readonly dobDay?: number;
  /** Country code (defaults to 77 = United States). */
  readonly countryCode?: number;
  /** Marketing opt-in bitmask (defaults to 0). */
  readonly marketingFlags?: number;
  /** Initial staff rights (defaults to 0). */
  readonly rights?: number;
  /** Initial player mod level (defaults to 0). */
  readonly playerModLevel?: number;
  /** Under-13 restriction flag (defaults to {@code false}). */
  readonly isUnder13?: boolean;
  /** Membership expiry epoch milliseconds (defaults to 0). */
  readonly memberUntilMs?: number;
  /** Optional custom initial snapshot (defaults to Lumbridge spawn). */
  readonly initialSnapshot?: PlayerSnapshot;
  /** Timestamp in epoch milliseconds (defaults to {@code Date.now()}). */
  readonly nowMs?: number;
}

/** Result of creating an account, handling username collisions cleanly. */
export type CreateAccountOutcome =
  | {
      /** Account and initial save were created atomically. */
      readonly ok: true;
      /** Newly persisted account record. */
      readonly account: AccountRecord;
    }
  | {
      /** Creation rejected due to invalid or duplicate username. */
      readonly ok: false;
      /** Machine-readable rejection reason. */
      readonly reason: "INVALID_USERNAME" | "USERNAME_TAKEN";
    };

/** Moderation field updates applied to an existing account. */
export interface AccountModerationPatch {
  /** Optional updated rights level. */
  readonly rights?: number;
  /** Optional updated player moderator tier byte. */
  readonly playerModLevel?: number;
  /** Optional updated membership expiry epoch ms. */
  readonly memberUntilMs?: number;
  /** Optional updated mute expiry epoch ms. */
  readonly mutedUntilMs?: number;
  /** Optional updated ban expiry epoch ms. */
  readonly bannedUntilMs?: number;
  /** Optional updated quickchat restriction flag. */
  readonly isQuickChatRestricted?: boolean;
  /** Optional updated quickchat override flag. */
  readonly isQuickChatOverride?: boolean;
}

function mapAccountRow(row: AccountsTable): AccountRecord {
  return {
    id: row.id,
    usernameNormalized: row.username_normalized,
    displayName: row.display_name,
    passwordHash: row.password_hash,
    email: row.email,
    dobYear: row.dob_year,
    dobMonth: row.dob_month,
    dobDay: row.dob_day,
    countryCode: row.country_code,
    marketingFlags: row.marketing_flags,
    rights: row.rights,
    playerModLevel: row.player_mod_level,
    isUnder13: row.is_under_13 !== 0,
    isQuickChatRestricted: row.is_quickchat_restricted !== 0,
    isQuickChatOverride: row.is_quickchat_override !== 0,
    memberUntilMs: row.member_until_ms,
    mutedUntilMs: row.muted_until_ms,
    bannedUntilMs: row.banned_until_ms,
    createdAtMs: row.created_at_ms,
    updatedAtMs: row.updated_at_ms,
  };
}

function buildNameCandidates(normalizedBase: string, count: number): readonly string[] {
  const stem = normalizedBase.slice(0, 9);
  const candidates: string[] = [];
  for (let suffix = 1; suffix <= count * 4; suffix += 1) {
    const candidate = `${stem}${suffix}`.slice(0, 12);
    if (candidate !== normalizedBase && !candidates.includes(candidate)) {
      candidates.push(candidate);
    }
  }
  return candidates;
}

/** Kysely repository managing persistent accounts and Base37 username lookups. */
export class AccountRepository {
  readonly #db: Kysely<DatabaseSchema>;

  /** Creates an account repository bound to a Kysely database instance. */
  constructor(db: Kysely<DatabaseSchema>) {
    this.#db = db;
  }

  /** Finds an account by its UUIDv7 identifier. */
  async findById(accountId: string): Promise<AccountRecord | undefined> {
    const row = await this.#db
      .selectFrom("accounts")
      .selectAll()
      .where("id", "=", accountId)
      .executeTakeFirst();
    return row === undefined ? undefined : mapAccountRow(row);
  }

  /** Finds an account by raw or canonical username (Base37-normalized). */
  async findByUsername(rawUsername: string): Promise<AccountRecord | undefined> {
    const normalized = normalizeUsername(rawUsername);
    if (normalized.length === 0) {
      return undefined;
    }
    const row = await this.#db
      .selectFrom("accounts")
      .selectAll()
      .where("username_normalized", "=", normalized)
      .executeTakeFirst();
    return row === undefined ? undefined : mapAccountRow(row);
  }

  /** Returns {@code true} if {@code rawUsername} normalizes to a valid unused Base37 name. */
  async isUsernameAvailable(rawUsername: string): Promise<boolean> {
    const normalized = normalizeUsername(rawUsername);
    if (normalized.length === 0) {
      return false;
    }
    const existing = await this.#db
      .selectFrom("accounts")
      .select("id")
      .where("username_normalized", "=", normalized)
      .executeTakeFirst();
    return existing === undefined;
  }

  /** Returns up to {@code limit} available Base37 username alternatives derived from {@code rawUsername}. */
  async suggestAvailableUsernames(rawUsername: string, limit = 5): Promise<readonly string[]> {
    const normalized = normalizeUsername(rawUsername);
    const stem = normalized.length > 0 ? normalized : "player";
    const candidates = buildNameCandidates(stem, Math.max(1, limit));
    if (candidates.length === 0) {
      return [];
    }
    const takenRows = await this.#db
      .selectFrom("accounts")
      .select("username_normalized")
      .where("username_normalized", "in", candidates)
      .execute();
    const taken = new Set<string>(takenRows.map((row) => row.username_normalized));
    return candidates.filter((candidate) => !taken.has(candidate)).slice(0, limit);
  }

  /** Atomically inserts a new account row and its initial Lumbridge {@code player_saves} row. */
  async createAccount(input: CreateAccountInput): Promise<CreateAccountOutcome> {
    const normalized = normalizeUsername(input.username);
    if (normalized.length === 0 || normalized.length > 12) {
      return { ok: false, reason: "INVALID_USERNAME" };
    }

    const nowMs = input.nowMs ?? Date.now();
    const accountId = generateUuidV7(nowMs);
    const passwordHash = await hashPassword(input.password);
    const snapshot = input.initialSnapshot ?? createDefaultPlayerSnapshot();

    const accountRow: AccountsTable = {
      id: accountId,
      username_normalized: normalized,
      display_name: formatDisplayName(normalized),
      password_hash: passwordHash,
      email: input.email ?? "",
      dob_year: input.dobYear ?? 2000,
      dob_month: input.dobMonth ?? 1,
      dob_day: input.dobDay ?? 1,
      country_code: input.countryCode ?? 77,
      marketing_flags: input.marketingFlags ?? 0,
      rights: input.rights ?? 0,
      player_mod_level: input.playerModLevel ?? 0,
      is_under_13: (input.isUnder13 ?? false) ? 1 : 0,
      is_quickchat_restricted: (input.isUnder13 ?? false) ? 1 : 0,
      is_quickchat_override: 0,
      member_until_ms: input.memberUntilMs ?? 0,
      muted_until_ms: 0,
      banned_until_ms: 0,
      created_at_ms: nowMs,
      updated_at_ms: nowMs,
    };

    try {
      await this.#db.transaction().execute(async (tx) => {
        await tx.insertInto("accounts").values(accountRow).execute();
        await tx
          .insertInto("player_saves")
          .values({
            account_id: accountId,
            schema_version: snapshot.schemaVersion,
            save_seq: 0,
            lease_epoch: 0,
            coord_x: snapshot.x,
            coord_z: snapshot.z,
            plane: snapshot.plane,
            run_energy: snapshot.runEnergy,
            total_level: computeTotalLevel(snapshot.skills),
            combat_level: computeCombatLevel(snapshot.skills),
            payload_json: serializePlayerSnapshot(snapshot),
            saved_at_ms: nowMs,
          })
          .execute();
      });
    } catch (error) {
      const existing = await this.findByUsername(normalized);
      if (existing !== undefined) {
        return { ok: false, reason: "USERNAME_TAKEN" };
      }
      throw error;
    }

    return { ok: true, account: mapAccountRow(accountRow) };
  }

  /** Applies moderation or membership updates to an existing account. */
  async updateModeration(
    accountId: string,
    patch: AccountModerationPatch,
    nowMs: number = Date.now(),
  ): Promise<boolean> {
    const updateValues: Partial<AccountsTable> = {
      updated_at_ms: nowMs,
      ...(patch.rights === undefined ? {} : { rights: patch.rights }),
      ...(patch.playerModLevel === undefined ? {} : { player_mod_level: patch.playerModLevel }),
      ...(patch.memberUntilMs === undefined ? {} : { member_until_ms: patch.memberUntilMs }),
      ...(patch.mutedUntilMs === undefined ? {} : { muted_until_ms: patch.mutedUntilMs }),
      ...(patch.bannedUntilMs === undefined ? {} : { banned_until_ms: patch.bannedUntilMs }),
      ...(patch.isQuickChatRestricted === undefined
        ? {}
        : { is_quickchat_restricted: patch.isQuickChatRestricted ? 1 : 0 }),
      ...(patch.isQuickChatOverride === undefined
        ? {}
        : { is_quickchat_override: patch.isQuickChatOverride ? 1 : 0 }),
    };

    const result = await this.#db
      .updateTable("accounts")
      .set(updateValues)
      .where("id", "=", accountId)
      .executeTakeFirst();
    return Number(result.numUpdatedRows) > 0;
  }
}
