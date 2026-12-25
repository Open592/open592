import type { WorldDirectorySnapshot, WorldLifecycleState, WorldMetadata } from "@open592/protocol";

import type {
  AccountCreationResult,
  AcquireSessionRequest,
  AcquireSessionResult,
  CheckDobRequest,
  CheckNameRequest,
  CheckpointPlayerRequest,
  CheckpointPlayerResult,
  CreateAccountRequest,
  NameCheckResult,
  ReleaseSessionRequest,
  ReleaseSessionResult,
  SuitabilityRequest,
  SuitabilityResult,
} from "./sessionContracts.ts";

/** String-framed bidirectional RPC transport contract compatible with Cap'n Web. */
export interface CoordinatorRpcTransport {
  /** Always {@code "string"} for JSON text framing. */
  readonly encodingLevel?: "string";
  /** Sends a serialized RPC message frame to the peer. */
  send(message: string): void | Promise<void>;
  /** Receives the next serialized RPC message frame, rejecting on disconnect. */
  receive(): Promise<string>;
  /** Aborts and closes the transport after a fatal session error. */
  abort?(reason: unknown): void;
}

/** Active player lease summary reported by a world during heartbeats and reconnects. */
export interface ActiveLeaseReport {
  /** Account UUIDv7 currently held by the world. */
  readonly accountId: string;
  /** Monotonic fencing epoch issued when the world acquired the session. */
  readonly leaseEpoch: number;
}

/** Request sent by a world server to register or resume its presence with the Coordinator. */
export interface WorldRegisterRequest {
  /** Public world metadata advertised in the world directory. */
  readonly metadata: WorldMetadata;
  /** Active player leases currently held by this world instance (non-empty on reconnect). */
  readonly activeLeases: readonly ActiveLeaseReport[];
}

/** Rejection codes returned when the Coordinator refuses a world registration request. */
export type WorldRegisterRejectReason = "EVICTED" | "WORLD_ID_CONFLICT" | "UNAUTHORIZED";

/** Result returned by the Coordinator when a world registers or reconnects. */
export type WorldRegisterResult =
  | {
      /** Registration succeeded and the world is admitted to the directory. */
      readonly accepted: true;
      /** Recommended heartbeat interval in milliseconds. */
      readonly heartbeatIntervalMs: number;
      /** Coordinator-side lease TTL in milliseconds before eviction. */
      readonly leaseTtlMs: number;
    }
  | {
      /** Registration was rejected. */
      readonly accepted: false;
      /** Machine-readable rejection code. */
      readonly reason: WorldRegisterRejectReason;
      /** Human-readable diagnostic message. */
      readonly message: string;
    };

/** Periodic liveness and load report sent from a world server to the Coordinator. */
export interface WorldHeartbeatRequest {
  /** Numeric world id. */
  readonly worldId: number;
  /** Ephemeral process instance identifier. */
  readonly instanceId: string;
  /** Current world lifecycle state. */
  readonly state: WorldLifecycleState;
  /** Number of currently connected players on this world. */
  readonly playerCount: number;
  /** Duration in milliseconds of the most recent 600ms game tick. */
  readonly tickDurationMs: number;
  /** Active account leases that should have their TTL renewed. */
  readonly activeLeases: readonly ActiveLeaseReport[];
}

/** Coordinator acknowledgement of a world heartbeat, including any fenced/revoked accounts. */
export type WorldHeartbeatResult =
  | {
      /** Heartbeat accepted and leases renewed. */
      readonly ok: true;
      /** Account IDs whose leases are no longer valid on this world and must be dropped locally. */
      readonly revokedAccountIds: readonly string[];
    }
  | {
      /** World instance has been evicted by the Coordinator and must self-fence. */
      readonly ok: false;
      /** Always {@code true} when the world instance has been evicted. */
      readonly evicted: true;
    };

/** Bidirectional control callback interface hosted on each World and invoked by the Coordinator. */
export interface WorldControlHandler {
  /** Instructs the world to immediately flush and disconnect {@code accountId}. */
  kickPlayer(accountId: string, reason: string): Promise<void>;
  /** Instructs the world to broadcast {@code UPDATE_REBOOT_TIMER (92)} and drain cleanly. */
  initiateShutdown(countdownTicks: number, reason: string): Promise<void>;
}

/** Authoritative service interface implemented by {@code @open592/coordinator}. */
export interface CoordinatorServiceHandler {
  /** Registers or resumes a world instance and binds its bidirectional {@code control} handle. */
  registerWorld(
    request: WorldRegisterRequest,
    control: WorldControlHandler,
  ): Promise<WorldRegisterResult>;
  /** Records a world heartbeat, renews active leases, and returns any revoked account IDs. */
  heartbeatWorld(request: WorldHeartbeatRequest): Promise<WorldHeartbeatResult>;
  /** Updates a world's lifecycle state (e.g. {@code DRAINING} or {@code OFFLINE}). */
  setWorldState(worldId: number, instanceId: string, state: WorldLifecycleState): Promise<void>;
  /** Cleanly removes a world instance from the live directory after flush completion. */
  deregisterWorld(worldId: number, instanceId: string): Promise<void>;
  /** Authenticates a login, acquires an exclusive fenced lease, and loads the player snapshot. */
  acquirePlayerSession(request: AcquireSessionRequest): Promise<AcquireSessionResult>;
  /** Atomically persists a fenced player checkpoint without releasing the lease. */
  checkpointPlayer(request: CheckpointPlayerRequest): Promise<CheckpointPlayerResult>;
  /** Atomically persists a final player snapshot and releases the active session lease. */
  releasePlayerSession(request: ReleaseSessionRequest): Promise<ReleaseSessionResult>;
  /** Returns the current world directory snapshot for service-23 {@code REQUEST_WORLDLIST}. */
  listWorlds(clientChecksum: number): Promise<WorldDirectorySnapshot>;
  /** Authenticates lobby credentials and selects an eligible world for service-24 redirect. */
  checkWorldSuitability(request: SuitabilityRequest): Promise<SuitabilityResult>;
  /** Validates date of birth and country for service-20 {@code CREATE_CHECK_DOB}. */
  checkAccountDob(request: CheckDobRequest): Promise<AccountCreationResult>;
  /** Checks username availability and generates suggestions for service-21 {@code CREATE_CHECK_NAME}. */
  checkAccountName(request: CheckNameRequest): Promise<NameCheckResult>;
  /** Creates a new account and default Lumbridge save for service-22 {@code CREATE_ACCOUNT}. */
  createAccount(request: CreateAccountRequest): Promise<AccountCreationResult>;
  /** Optional lifecycle hook invoked when a world's RPC transport disconnects. */
  onWorldConnectionLost?(worldId: number, instanceId: string): void;
}

/** Transport-agnostic client interface consumed identically by Worlds and Entry nodes in-memory or over WebSocket. */
export interface CoordinatorClient {
  /** Registers or resumes a world instance and installs {@code control} for Coordinator push commands. */
  registerWorld(
    request: WorldRegisterRequest,
    control: WorldControlHandler,
  ): Promise<WorldRegisterResult>;
  /** Sends a liveness heartbeat and renews active player leases. */
  heartbeatWorld(request: WorldHeartbeatRequest): Promise<WorldHeartbeatResult>;
  /** Transitions the registered world's lifecycle state. */
  setWorldState(worldId: number, instanceId: string, state: WorldLifecycleState): Promise<void>;
  /** Deregisters the world cleanly during shutdown. */
  deregisterWorld(worldId: number, instanceId: string): Promise<void>;
  /** Acquires an exclusive player session lease and loads the player snapshot. */
  acquirePlayerSession(request: AcquireSessionRequest): Promise<AcquireSessionResult>;
  /** Persists a fenced mid-session player checkpoint. */
  checkpointPlayer(request: CheckpointPlayerRequest): Promise<CheckpointPlayerResult>;
  /** Persists a final fenced snapshot and releases the player session lease. */
  releasePlayerSession(request: ReleaseSessionRequest): Promise<ReleaseSessionResult>;
  /** Fetches the live world directory snapshot for service-23 clients. */
  listWorlds(clientChecksum: number): Promise<WorldDirectorySnapshot>;
  /** Resolves the best world id for service-24 {@code CHECK_WORLD_SUITABILITY}. */
  checkWorldSuitability(request: SuitabilityRequest): Promise<SuitabilityResult>;
  /** Validates date of birth and country for service-20 clients. */
  checkAccountDob(request: CheckDobRequest): Promise<AccountCreationResult>;
  /** Checks username availability for service-21 clients. */
  checkAccountName(request: CheckNameRequest): Promise<NameCheckResult>;
  /** Registers a new account for service-22 clients. */
  createAccount(request: CreateAccountRequest): Promise<AccountCreationResult>;
  /** Returns {@code true} when an active RPC transport session is currently open. */
  isConnected(): boolean;
  /** Cleanly closes the underlying transport session and stops any reconnect supervision. */
  close(): Promise<void>;
}
