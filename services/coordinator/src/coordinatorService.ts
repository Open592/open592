import type {
  AccountCreationResult,
  AcquireSessionRequest,
  AcquireSessionResult,
  CheckDobRequest,
  CheckNameRequest,
  CheckpointPlayerRequest,
  CheckpointPlayerResult,
  CoordinatorServiceHandler,
  CreateAccountRequest,
  NameCheckResult,
  ReleaseSessionRequest,
  ReleaseSessionResult,
  SuitabilityRequest,
  SuitabilityResult,
  WorldControlHandler,
  WorldHeartbeatRequest,
  WorldHeartbeatResult,
  WorldRegisterRequest,
  WorldRegisterResult,
} from "@open592/coordinator-api";
import type { Logger } from "@open592/logging";
import { STAFF_RIGHTS } from "@open592/protocol";
import type { StaffRights, WorldDirectorySnapshot, WorldLifecycleState } from "@open592/protocol";
import type { Open592Storage } from "@open592/storage";

import {
  handleCheckAccountName,
  handleCreateAccount,
  validateDobAndCountry,
} from "./accountCreation.ts";
import {
  acquireSessionForWorld,
  authenticateAccount,
  defaultMembershipDeadlineMs,
  toAccountSummary,
} from "./sessionAuthenticator.ts";
import type { CoordinatorAuthMode, CoordinatorServiceOptions } from "./sessionAuthenticator.ts";
import { WorldDirectory } from "./worldDirectory.ts";
import type { EvictedWorld } from "./worldDirectory.ts";

export type { CoordinatorAuthMode, CoordinatorServiceOptions };

const DEFAULT_HEARTBEAT_INTERVAL_MS = 5_000;
const DEFAULT_LEASE_TTL_MS = 15_000;
const DEFAULT_EVICTION_HOP_BLOCK_MS = 10_000;

/** Authoritative multi-world Coordinator implementing auth, leases, saves, and world directory. */
export class CoordinatorService implements CoordinatorServiceHandler {
  readonly #storage: Open592Storage;
  readonly #logger: Logger;
  readonly #authMode: CoordinatorAuthMode;
  readonly #leaseTtlMs: number;
  readonly #evictionHopBlockMs: number;
  readonly #grantDefaultMembership: boolean;
  readonly #defaultAccountRights: StaffRights;
  readonly #now: () => number;
  readonly #directory: WorldDirectory;

  /** Constructs a Coordinator service bound to {@code options.storage}. */
  constructor(options: CoordinatorServiceOptions) {
    const heartbeatIntervalMs = options.heartbeatIntervalMs ?? DEFAULT_HEARTBEAT_INTERVAL_MS;
    const leaseTtlMs = options.leaseTtlMs ?? DEFAULT_LEASE_TTL_MS;
    this.#storage = options.storage;
    this.#logger = options.logger;
    this.#authMode = options.authMode ?? "dev-auto-create";
    this.#leaseTtlMs = leaseTtlMs;
    this.#evictionHopBlockMs = options.evictionHopBlockMs ?? DEFAULT_EVICTION_HOP_BLOCK_MS;
    this.#grantDefaultMembership =
      options.grantDefaultMembership ?? this.#authMode === "dev-auto-create";
    this.#defaultAccountRights =
      this.#authMode === "dev-auto-create"
        ? (options.defaultAccountRights ?? STAFF_RIGHTS.PLAYER)
        : STAFF_RIGHTS.PLAYER;
    this.#now = options.now ?? ((): number => Date.now());
    this.#directory = new WorldDirectory(heartbeatIntervalMs, leaseTtlMs);
  }

  /** Live world directory maintained by this Coordinator. */
  get directory(): WorldDirectory {
    return this.#directory;
  }

  /** Registers or resumes a game world instance and retains its bidirectional push control handle. */
  registerWorld(
    request: WorldRegisterRequest,
    control: WorldControlHandler,
  ): Promise<WorldRegisterResult> {
    const result = this.#directory.registerWorld(request, control, this.#now());
    if (result.accepted) {
      this.#logger.info("world.registered", "Registered game world in Coordinator directory.", {
        world_id: request.metadata.worldId,
        instance_id: request.metadata.instanceId,
        checksum: this.#directory.checksum,
      });
    } else {
      this.#logger.warn("world.register_rejected", "Rejected game world registration.", {
        world_id: request.metadata.worldId,
        reason: result.reason,
      });
    }
    return Promise.resolve(result);
  }

  /** Records a world liveness heartbeat, renews its active leases, and reports any revoked accounts. */
  async heartbeatWorld(request: WorldHeartbeatRequest): Promise<WorldHeartbeatResult> {
    const nowMs = this.#now();
    if (!this.#directory.recordHeartbeat(request, nowMs)) {
      return { ok: false, evicted: true };
    }
    const revokedAccountIds = await this.#storage.leases.renewWorldLeases(
      request.worldId,
      request.instanceId,
      request.activeLeases,
      nowMs + this.#leaseTtlMs,
    );
    return { ok: true, revokedAccountIds };
  }

  /** Updates a world's lifecycle state ({@code ONLINE}, {@code DRAINING}, {@code OFFLINE}). */
  setWorldState(worldId: number, instanceId: string, state: WorldLifecycleState): Promise<void> {
    this.#directory.setWorldState(worldId, instanceId, state);
    this.#logger.info("world.state_changed", "Updated game world lifecycle state.", {
      world_id: worldId,
      instance_id: instanceId,
      state,
    });
    return Promise.resolve();
  }

  /** Marks a cleanly shut down world offline and releases its control handle. */
  deregisterWorld(worldId: number, instanceId: string): Promise<void> {
    this.#directory.deregisterWorld(worldId, instanceId);
    this.#logger.info("world.deregistered", "Deregistered game world cleanly.", {
      world_id: worldId,
      instance_id: instanceId,
    });
    return Promise.resolve();
  }

  /** Clears a world's push handle on transport drop while preserving grace until TTL expiry. */
  onWorldConnectionLost(worldId: number, instanceId: string): void {
    this.#directory.markConnectionLost(worldId, instanceId);
    this.#logger.warn("world.connection_lost", "World RPC transport dropped; awaiting reconnect.", {
      world_id: worldId,
      instance_id: instanceId,
    });
  }

  /** Authenticates credentials, acquires a fenced lease epoch, and loads the authoritative save. */
  acquirePlayerSession(request: AcquireSessionRequest): Promise<AcquireSessionResult> {
    return acquireSessionForWorld(
      this.#storage,
      this.#directory.getWorld(request.worldId),
      request,
      this.#authMode,
      this.#grantDefaultMembership,
      this.#leaseTtlMs,
      this.#now(),
      this.#defaultAccountRights,
    );
  }

  /** Persists a fenced mid-session player checkpoint iff the world still owns {@code leaseEpoch}. */
  checkpointPlayer(request: CheckpointPlayerRequest): Promise<CheckpointPlayerResult> {
    return this.#storage.saves.checkpointFenced({
      accountId: request.accountId,
      worldId: request.worldId,
      worldInstanceId: request.instanceId,
      leaseEpoch: request.leaseEpoch,
      saveSeq: request.saveSeq,
      reason: request.reason,
      snapshot: request.snapshot,
      nowMs: this.#now(),
    });
  }

  /** Commits a final fenced snapshot and unlocks the player's distributed session lease. */
  async releasePlayerSession(request: ReleaseSessionRequest): Promise<ReleaseSessionResult> {
    const ok = await this.#storage.leases.releaseLeaseWithSave({
      accountId: request.accountId,
      worldId: request.worldId,
      worldInstanceId: request.instanceId,
      leaseEpoch: request.leaseEpoch,
      saveSeq: request.saveSeq,
      reason: request.reason,
      snapshot: request.snapshot,
      nowMs: this.#now(),
      ...(request.hopBlockMs === undefined ? {} : { hopBlockMs: request.hopBlockMs }),
    });
    return ok ? { ok: true } : { ok: false, reason: "STALE_LEASE" };
  }

  /** Returns the current live world directory snapshot for service-23 {@code REQUEST_WORLDLIST}. */
  listWorlds(_clientChecksum: number): Promise<WorldDirectorySnapshot> {
    return Promise.resolve(this.#directory.snapshot());
  }

  /** Authenticates credentials and picks the least-loaded eligible world for service-24 redirect. */
  async checkWorldSuitability(request: SuitabilityRequest): Promise<SuitabilityResult> {
    const nowMs = this.#now();
    const auth = await authenticateAccount(
      this.#storage,
      this.#authMode,
      this.#grantDefaultMembership,
      request.username,
      request.password,
      nowMs,
      this.#defaultAccountRights,
    );
    if (!auth.ok) {
      return auth;
    }
    const summary = toAccountSummary(auth.account, nowMs);
    return this.#directory.selectSuitableWorld({
      isMembersAccount: summary.isMembersAccount,
      isQuickChatRestricted: summary.isQuickChatRestricted && !summary.isQuickChatOverride,
    });
  }

  /** Validates birth date and country for service-20 {@code CREATE_CHECK_DOB}. */
  checkAccountDob(request: CheckDobRequest): Promise<AccountCreationResult> {
    return Promise.resolve(validateDobAndCountry(request, this.#now()));
  }

  /** Checks username availability and returns suggestions for service-21 {@code CREATE_CHECK_NAME}. */
  checkAccountName(request: CheckNameRequest): Promise<NameCheckResult> {
    return handleCheckAccountName(this.#storage, request);
  }

  /** Validates and creates a new account for service-22 {@code CREATE_ACCOUNT}. */
  createAccount(request: CreateAccountRequest): Promise<AccountCreationResult> {
    const nowMs = this.#now();
    return handleCreateAccount(
      this.#storage,
      request,
      defaultMembershipDeadlineMs(this.#grantDefaultMembership, nowMs),
      nowMs,
    );
  }

  /** Evicts worlds past {@code leaseTtlMs} and expires their active leases with a hop-block window. */
  async sweepExpiredWorlds(): Promise<readonly EvictedWorld[]> {
    const nowMs = this.#now();
    const evicted = this.#directory.evictExpiredWorlds(nowMs);
    if (evicted.length === 0) {
      return evicted;
    }
    await Promise.all(
      evicted.map(async (world) => {
        const leasesExpired = await this.#storage.leases.evictWorldLeases(
          world.worldId,
          world.instanceId,
          nowMs,
          this.#evictionHopBlockMs,
        );
        this.#logger.warn("world.evicted", "Evicted unresponsive world and expired leases.", {
          world_id: world.worldId,
          instance_id: world.instanceId,
          leases_expired: leasesExpired,
        });
      }),
    );
    return evicted;
  }

  /** Pushes an immediate kick directive over Cap'n Web to the world holding {@code accountId}. */
  async kickPlayer(accountId: string, reason: string): Promise<boolean> {
    const lease = await this.#storage.leases.findByAccountId(accountId);
    const control =
      lease !== undefined && lease.expiresAtMs > this.#now()
        ? this.#directory.getControl(lease.worldId)
        : undefined;
    if (control === undefined) {
      return false;
    }
    await control.kickPlayer(accountId, reason);
    return true;
  }

  /** Pushes a graceful shutdown countdown over Cap'n Web to {@code worldId}. */
  async initiateWorldShutdown(
    worldId: number,
    countdownTicks: number,
    reason: string,
  ): Promise<boolean> {
    const control = this.#directory.getControl(worldId);
    if (control === undefined) {
      return false;
    }
    await control.initiateShutdown(countdownTicks, reason);
    return true;
  }
}
