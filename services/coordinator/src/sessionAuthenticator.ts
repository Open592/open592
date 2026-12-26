import type {
  AccountSummary,
  AcquireSessionRequest,
  AcquireSessionResult,
} from "@open592/coordinator-api";
import type { Logger } from "@open592/logging";
import { LOGIN_STATUS, STAFF_RIGHTS, WORLD_FLAGS, normalizeUsername } from "@open592/protocol";
import type { LoginStatusCode, StaffRights } from "@open592/protocol";
import { verifyPassword } from "@open592/storage";
import type { AccountRecord, Open592Storage } from "@open592/storage";

import type { TrackedWorld } from "./worldDirectory.ts";

/** Authentication policy controlling whether unknown usernames auto-provision accounts. */
export type CoordinatorAuthMode = "dev-auto-create" | "strict";

/** Configuration options for {@link CoordinatorService}. */
export interface CoordinatorServiceOptions {
  /** Authoritative SQL storage facade (SQLite or PostgreSQL). */
  readonly storage: Open592Storage;
  /** Structured logger for auth, lease, and world-lifecycle telemetry. */
  readonly logger: Logger;
  /** Auth mode ({@code "dev-auto-create"} for local dev, {@code "strict"} for production). */
  readonly authMode?: CoordinatorAuthMode;
  /** Recommended heartbeat cadence returned to registering worlds (defaults to 5,000 ms). */
  readonly heartbeatIntervalMs?: number;
  /** Lease and heartbeat TTL before world eviction (defaults to 15,000 ms). */
  readonly leaseTtlMs?: number;
  /** Hop-block cooldown applied to leases evicted after a world crash (defaults to 10,000 ms). */
  readonly evictionHopBlockMs?: number;
  /** Whether accounts provisioned via dev auto-create or creation get dev membership. */
  readonly grantDefaultMembership?: boolean;
  /** Default staff rights granted to auto-provisioned accounts in {@code dev-auto-create} mode (defaults to 0). */
  readonly defaultAccountRights?: StaffRights;
  /** Optional deterministic clock source for unit tests (defaults to {@code Date.now}). */
  readonly now?: () => number;
}

const DEV_MEMBERSHIP_DURATION_MS = 10 * 365 * 24 * 60 * 60 * 1000;

/** Result of authenticating a username/password pair against {@link Open592Storage}. */
export type AuthenticateOutcome =
  | {
      /** Account found (or auto-provisioned in dev mode), password verified, and not banned. */
      readonly ok: true;
      /** Authenticated account record. */
      readonly account: AccountRecord;
    }
  | {
      /** Authentication rejected with a revision-592 login status code. */
      readonly ok: false;
      /** Revision-592 status code ({@code 3}, {@code 4}, or {@code 13}). */
      readonly status: LoginStatusCode;
    };

/** Computes the default membership deadline for newly created accounts based on configuration. */
export function defaultMembershipDeadlineMs(
  grantDefaultMembership: boolean,
  nowMs: number,
): number {
  return grantDefaultMembership ? nowMs + DEV_MEMBERSHIP_DURATION_MS : 0;
}

/** Projects a persisted {@link AccountRecord} into the wire-ready {@link AccountSummary}. */
export function toAccountSummary(account: AccountRecord, nowMs: number): AccountSummary {
  return {
    accountId: account.id,
    usernameNormalized: account.usernameNormalized,
    displayName: account.displayName,
    rights: account.rights,
    playerModLevel: account.playerModLevel,
    isMembersAccount: account.memberUntilMs > nowMs,
    isUnder13: account.isUnder13,
    isQuickChatRestricted: account.isQuickChatRestricted,
    isQuickChatOverride: account.isQuickChatOverride,
    isChatMuted: account.mutedUntilMs > nowMs,
  };
}

/** Authenticates {@code rawUsername} and {@code password} according to {@code authMode}. */
export async function authenticateAccount(
  storage: Open592Storage,
  authMode: CoordinatorAuthMode,
  grantDefaultMembership: boolean,
  rawUsername: string,
  password: string,
  nowMs: number,
  defaultAccountRights: StaffRights = STAFF_RIGHTS.PLAYER,
): Promise<AuthenticateOutcome> {
  const normalized = normalizeUsername(rawUsername);
  if (normalized.length === 0 || normalized.length > 12) {
    return { ok: false, status: LOGIN_STATUS.INVALID_CREDENTIALS };
  }

  let account = await storage.accounts.findByUsername(normalized);
  if (account === undefined) {
    if (authMode !== "dev-auto-create") {
      return { ok: false, status: LOGIN_STATUS.INVALID_CREDENTIALS };
    }
    const created = await storage.accounts.createAccount({
      username: normalized,
      password: password.length > 0 ? password : "dev-password",
      rights: defaultAccountRights,
      memberUntilMs: defaultMembershipDeadlineMs(grantDefaultMembership, nowMs),
      nowMs,
    });
    if (created.ok) {
      account = created.account;
    } else {
      const raced = await storage.accounts.findByUsername(normalized);
      if (raced === undefined) {
        return { ok: false, status: LOGIN_STATUS.COULD_NOT_COMPLETE };
      }
      account = raced;
    }
  } else if (authMode === "strict") {
    const valid = await verifyPassword(password, account.passwordHash);
    if (!valid) {
      return { ok: false, status: LOGIN_STATUS.INVALID_CREDENTIALS };
    }
  }

  if (account.bannedUntilMs > nowMs) {
    return { ok: false, status: LOGIN_STATUS.ACCOUNT_DISABLED };
  }

  return { ok: true, account };
}

/** Acquires or resumes a fenced session lease and loads the authoritative player snapshot. */
export async function acquireSessionForWorld(
  storage: Open592Storage,
  world: TrackedWorld | undefined,
  request: AcquireSessionRequest,
  authMode: CoordinatorAuthMode,
  grantDefaultMembership: boolean,
  leaseTtlMs: number,
  nowMs: number,
  defaultAccountRights: StaffRights = STAFF_RIGHTS.PLAYER,
): Promise<AcquireSessionResult> {
  if (world === undefined || world.metadata.instanceId !== request.instanceId) {
    return { ok: false, status: LOGIN_STATUS.LOGINSERVER_OFFLINE };
  }
  if (world.state === "DRAINING") {
    return { ok: false, status: LOGIN_STATUS.SERVER_UPDATING };
  }
  if (world.state !== "ONLINE") {
    return { ok: false, status: LOGIN_STATUS.LOGINSERVER_OFFLINE };
  }
  if (!request.isReconnect && world.playerCount >= world.metadata.maxPlayers) {
    return { ok: false, status: LOGIN_STATUS.WORLD_FULL };
  }

  const auth = await authenticateAccount(
    storage,
    authMode,
    grantDefaultMembership,
    request.username,
    request.password,
    nowMs,
    defaultAccountRights,
  );
  if (!auth.ok) {
    return auth;
  }

  const { account } = auth;
  const isMembersWorld = (world.metadata.flags & WORLD_FLAGS.MEMBERS) !== 0;
  if (isMembersWorld && account.memberUntilMs <= nowMs) {
    return { ok: false, status: LOGIN_STATUS.MEMBERS_REQUIRED };
  }

  const leaseOutcome = await storage.leases.acquireLease({
    accountId: account.id,
    worldId: request.worldId,
    worldInstanceId: request.instanceId,
    nowMs,
    ttlMs: leaseTtlMs,
  });

  let leaseEpoch: number;
  if (leaseOutcome.ok) {
    leaseEpoch = leaseOutcome.lease.leaseEpoch;
  } else if (leaseOutcome.reason === "HOP_BLOCKED") {
    return {
      ok: false,
      status: LOGIN_STATUS.TRANSFER_WAIT,
      hopBlockSeconds: Math.max(1, Math.ceil(leaseOutcome.remainingMs / 1_000)),
    };
  } else if (
    request.isReconnect &&
    leaseOutcome.existing.worldId === request.worldId &&
    leaseOutcome.existing.worldInstanceId === request.instanceId
  ) {
    await storage.leases.renewWorldLeases(
      request.worldId,
      request.instanceId,
      [{ accountId: account.id, leaseEpoch: leaseOutcome.existing.leaseEpoch }],
      nowMs + leaseTtlMs,
    );
    leaseEpoch = leaseOutcome.existing.leaseEpoch;
  } else {
    return { ok: false, status: LOGIN_STATUS.ALREADY_LOGGED_IN };
  }

  const save = await storage.saves.loadByAccountId(account.id);
  if (save === undefined) {
    return { ok: false, status: LOGIN_STATUS.ERROR_LOADING_PROFILE };
  }

  return {
    ok: true,
    account: toAccountSummary(account, nowMs),
    leaseEpoch,
    saveSeq: save.saveSeq,
    snapshot: save.snapshot,
  };
}
