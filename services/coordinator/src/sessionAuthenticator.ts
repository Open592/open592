import type {
  AccountSummary,
  AcquireSessionRequest,
  AcquireSessionResult,
} from "@open592/coordinator-api";
import type { Logger } from "@open592/logging";
import { LOGIN_STATUS, WORLD_FLAGS } from "@open592/protocol";
import type { AccountRecord, Open592Storage } from "@open592/storage";

import type { AccountAuthenticator } from "./authenticator.ts";
import type { TrackedWorld } from "./worldDirectory.ts";

/** Configuration options for {@link CoordinatorService}. */
export interface CoordinatorServiceOptions {
  /** Authoritative SQL storage facade (SQLite or PostgreSQL). */
  readonly storage: Open592Storage;
  /** Structured logger for auth, lease, and world-lifecycle telemetry. */
  readonly logger: Logger;
  /** Credential verification strategy (defaults to {@link StrictAuthenticator}). */
  readonly authenticator?: AccountAuthenticator;
  /** Recommended heartbeat cadence returned to registering worlds (defaults to 5,000 ms). */
  readonly heartbeatIntervalMs?: number;
  /** Lease and heartbeat TTL before world eviction (defaults to 15,000 ms). */
  readonly leaseTtlMs?: number;
  /** Hop-block cooldown applied to leases evicted after a world crash (defaults to 10,000 ms). */
  readonly evictionHopBlockMs?: number;
  /** Whether accounts created through service 22 receive default membership (defaults to {@code false}). */
  readonly grantAccountCreationMembership?: boolean;
  /** Optional deterministic clock source for unit tests (defaults to {@code Date.now}). */
  readonly now?: () => number;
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

/** Authenticates via {@code authenticator}, acquires or resumes a fenced lease, and loads the player save. */
export async function acquireSessionForWorld(
  storage: Open592Storage,
  world: TrackedWorld | undefined,
  request: AcquireSessionRequest,
  authenticator: AccountAuthenticator,
  leaseTtlMs: number,
  nowMs: number,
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

  const auth = await authenticator.authenticate(storage, request.username, request.password, nowMs);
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
