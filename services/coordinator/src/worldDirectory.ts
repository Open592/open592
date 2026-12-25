import type {
  SuitabilityResult,
  WorldControlHandler,
  WorldHeartbeatRequest,
  WorldRegisterRequest,
  WorldRegisterResult,
} from "@open592/coordinator-api";
import { LOGIN_STATUS, WORLD_FLAGS } from "@open592/protocol";
import type {
  WorldDirectoryEntry,
  WorldDirectorySnapshot,
  WorldLifecycleState,
  WorldMetadata,
} from "@open592/protocol";

/** Live tracking record for a single registered world in the Coordinator directory. */
export interface TrackedWorld {
  /** Public world metadata advertised to clients. */
  metadata: WorldMetadata;
  /** Current lifecycle state of this world. */
  state: WorldLifecycleState;
  /** Latest reported player count (-1 when offline/evicted). */
  playerCount: number;
  /** Latest reported 600ms tick execution duration in milliseconds. */
  tickDurationMs: number;
  /** Timestamp in epoch milliseconds of the most recent registration or heartbeat. */
  lastHeartbeatAtMs: number;
  /** Active bidirectional Cap'n Web control handle for Coordinator-initiated commands. */
  control: WorldControlHandler | undefined;
}

/** Eligibility criteria used by {@link WorldDirectory.selectSuitableWorld}. */
export interface WorldEligibility {
  /** Whether the account has active membership privileges. */
  readonly isMembersAccount: boolean;
  /** Whether the account is restricted to quickchat worlds/channels. */
  readonly isQuickChatRestricted: boolean;
}

/** Evicted world descriptor returned by {@link WorldDirectory.evictExpiredWorlds}. */
export interface EvictedWorld {
  /** Numeric world id whose heartbeat TTL elapsed. */
  readonly worldId: number;
  /** Ephemeral process instance id that was evicted. */
  readonly instanceId: string;
}

function metadataChanged(left: WorldMetadata, right: WorldMetadata): boolean {
  return (
    left.worldId !== right.worldId ||
    left.publicHost !== right.publicHost ||
    left.location.flagId !== right.location.flagId ||
    left.location.name !== right.location.name ||
    left.flags !== right.flags ||
    left.activity !== right.activity ||
    left.maxPlayers !== right.maxPlayers
  );
}

/** In-memory authoritative directory tracking live game worlds, checksums, and heartbeat eviction. */
export class WorldDirectory {
  readonly #worlds = new Map<number, TrackedWorld>();
  readonly #evictedInstances = new Set<string>();
  readonly #heartbeatIntervalMs: number;
  readonly #leaseTtlMs: number;
  #checksum = 1;

  /** Constructs an empty world directory with configured heartbeat and lease TTL timings. */
  constructor(heartbeatIntervalMs: number, leaseTtlMs: number) {
    this.#heartbeatIntervalMs = heartbeatIntervalMs;
    this.#leaseTtlMs = leaseTtlMs;
  }

  /** Monotonic 32-bit metadata checksum advertised in {@code REQUEST_WORLDLIST} (service 23). */
  get checksum(): number {
    return this.#checksum;
  }

  /** Returns the tracked record for {@code worldId}, or {@code undefined} if unregistered. */
  getWorld(worldId: number): TrackedWorld | undefined {
    return this.#worlds.get(worldId);
  }

  /** Returns the bidirectional control handle for {@code worldId} if online and connected. */
  getControl(worldId: number): WorldControlHandler | undefined {
    const entry = this.#worlds.get(worldId);
    if (entry === undefined || entry.state === "OFFLINE") {
      return undefined;
    }
    return entry.control;
  }

  /** Registers a new world instance or resumes an existing live instance after a brief RPC drop. */
  registerWorld(
    request: WorldRegisterRequest,
    control: WorldControlHandler,
    nowMs: number,
  ): WorldRegisterResult {
    const { metadata } = request;
    if (this.#evictedInstances.has(metadata.instanceId)) {
      return {
        accepted: false,
        reason: "EVICTED",
        message: `World ${metadata.worldId} instance '${metadata.instanceId}' was evicted.`,
      };
    }

    const existing = this.#worlds.get(metadata.worldId);
    if (
      existing !== undefined &&
      existing.metadata.instanceId !== metadata.instanceId &&
      existing.state !== "OFFLINE"
    ) {
      return {
        accepted: false,
        reason: "WORLD_ID_CONFLICT",
        message: `World ${metadata.worldId} is already owned by active instance '${existing.metadata.instanceId}'.`,
      };
    }

    const isSameInstance =
      existing !== undefined && existing.metadata.instanceId === metadata.instanceId;
    if (existing === undefined || metadataChanged(existing.metadata, metadata)) {
      this.#checksum = (this.#checksum + 1) >>> 0;
      if (this.#checksum === 0) {
        this.#checksum = 1;
      }
    }

    this.#worlds.set(metadata.worldId, {
      metadata,
      state: isSameInstance && existing.state === "DRAINING" ? "DRAINING" : "ONLINE",
      playerCount: isSameInstance ? Math.max(0, existing.playerCount) : 0,
      tickDurationMs: isSameInstance ? existing.tickDurationMs : 0,
      lastHeartbeatAtMs: nowMs,
      control,
    });

    return {
      accepted: true,
      heartbeatIntervalMs: this.#heartbeatIntervalMs,
      leaseTtlMs: this.#leaseTtlMs,
    };
  }

  /** Updates a world's live status on heartbeat, returning {@code false} if evicted or unrecognized. */
  recordHeartbeat(request: WorldHeartbeatRequest, nowMs: number): boolean {
    if (this.#evictedInstances.has(request.instanceId)) {
      return false;
    }
    const existing = this.#worlds.get(request.worldId);
    if (
      existing === undefined ||
      existing.metadata.instanceId !== request.instanceId ||
      existing.state === "OFFLINE"
    ) {
      return false;
    }
    existing.state = request.state;
    existing.playerCount = request.state === "OFFLINE" ? -1 : Math.max(0, request.playerCount);
    existing.tickDurationMs = request.tickDurationMs;
    existing.lastHeartbeatAtMs = nowMs;
    return true;
  }

  /** Transitions a world's lifecycle state when owned by {@code instanceId}. */
  setWorldState(worldId: number, instanceId: string, state: WorldLifecycleState): boolean {
    const existing = this.#worlds.get(worldId);
    if (existing === undefined || existing.metadata.instanceId !== instanceId) {
      return false;
    }
    existing.state = state;
    if (state === "OFFLINE") {
      existing.playerCount = -1;
      existing.control = undefined;
    }
    return true;
  }

  /** Marks a world cleanly offline and clears its RPC control handle. */
  deregisterWorld(worldId: number, instanceId: string): boolean {
    const existing = this.#worlds.get(worldId);
    if (existing === undefined || existing.metadata.instanceId !== instanceId) {
      return false;
    }
    existing.state = "OFFLINE";
    existing.playerCount = -1;
    existing.control = undefined;
    return true;
  }

  /** Clears the cached RPC push handle when a world's transport drops while awaiting reconnect or TTL expiry. */
  markConnectionLost(worldId: number, instanceId: string): void {
    const existing = this.#worlds.get(worldId);
    if (existing !== undefined && existing.metadata.instanceId === instanceId) {
      existing.control = undefined;
    }
  }

  /** Evicts all non-offline worlds whose last heartbeat exceeded {@code leaseTtlMs}. */
  evictExpiredWorlds(nowMs: number): readonly EvictedWorld[] {
    const evicted: EvictedWorld[] = [];
    for (const [worldId, entry] of this.#worlds) {
      if (entry.state === "OFFLINE") {
        continue;
      }
      if (nowMs - entry.lastHeartbeatAtMs >= this.#leaseTtlMs) {
        entry.state = "OFFLINE";
        entry.playerCount = -1;
        entry.control = undefined;
        this.#evictedInstances.add(entry.metadata.instanceId);
        evicted.push({ worldId, instanceId: entry.metadata.instanceId });
      }
    }
    return evicted;
  }

  /** Builds a {@link WorldDirectorySnapshot} for service-23 {@code REQUEST_WORLDLIST}. */
  snapshot(): WorldDirectorySnapshot {
    const worlds: WorldDirectoryEntry[] = [];
    for (const entry of this.#worlds.values()) {
      worlds.push({
        metadata: entry.metadata,
        state: entry.state,
        playerCount: entry.state === "OFFLINE" ? -1 : entry.playerCount,
      });
    }
    worlds.sort((left, right) => left.metadata.worldId - right.metadata.worldId);
    return {
      checksum: this.#checksum,
      worlds,
    };
  }

  /** Selects the least-loaded eligible {@code ONLINE} world for service-24 suitability redirect. */
  selectSuitableWorld(eligibility: WorldEligibility): SuitabilityResult {
    const onlineWorlds: TrackedWorld[] = [];
    for (const entry of this.#worlds.values()) {
      if (entry.state === "ONLINE") {
        onlineWorlds.push(entry);
      }
    }
    if (onlineWorlds.length === 0) {
      return { ok: false, status: LOGIN_STATUS.LOGINSERVER_OFFLINE };
    }

    const eligible = onlineWorlds.filter((entry) => {
      const isMembersWorld = (entry.metadata.flags & WORLD_FLAGS.MEMBERS) !== 0;
      if (isMembersWorld && !eligibility.isMembersAccount) {
        return false;
      }
      return true;
    });

    if (eligible.length === 0) {
      return { ok: false, status: LOGIN_STATUS.MEMBERS_REQUIRED };
    }

    const openWorlds = eligible.filter((entry) => entry.playerCount < entry.metadata.maxPlayers);
    if (openWorlds.length === 0) {
      return { ok: false, status: LOGIN_STATUS.WORLD_FULL };
    }

    openWorlds.sort((left, right) => {
      const leftRatio = left.playerCount / Math.max(1, left.metadata.maxPlayers);
      const rightRatio = right.playerCount / Math.max(1, right.metadata.maxPlayers);
      if (leftRatio !== rightRatio) {
        return leftRatio - rightRatio;
      }
      if (eligibility.isQuickChatRestricted) {
        const leftQc = (left.metadata.flags & WORLD_FLAGS.QUICKCHAT) === 0 ? 1 : 0;
        const rightQc = (right.metadata.flags & WORLD_FLAGS.QUICKCHAT) === 0 ? 1 : 0;
        if (leftQc !== rightQc) {
          return leftQc - rightQc;
        }
      }
      return left.metadata.worldId - right.metadata.worldId;
    });

    const chosen = openWorlds[0];
    if (chosen === undefined) {
      return { ok: false, status: LOGIN_STATUS.LOGINSERVER_OFFLINE };
    }
    return { ok: true, worldId: chosen.metadata.worldId };
  }
}
