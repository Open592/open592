import { RpcSession } from "capnweb";
import type { RpcStub } from "capnweb";

import type { Logger } from "@open592/logging";
import type { WorldDirectorySnapshot, WorldLifecycleState } from "@open592/protocol";

import { WorldControlRpcTarget } from "./capnwebServer.ts";
import type { CoordinatorRpcRoot } from "./capnwebServer.ts";
import type {
  CoordinatorClient,
  CoordinatorRpcTransport,
  WorldControlHandler,
  WorldHeartbeatRequest,
  WorldHeartbeatResult,
  WorldRegisterRequest,
  WorldRegisterResult,
} from "./contracts.ts";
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

/** Factory invoked to establish a fresh Cap'n Web transport on startup and reconnect. */
export type CoordinatorTransportFactory = () => Promise<CoordinatorRpcTransport>;

/** Supervision options for {@link ManagedCoordinatorClient}. */
export interface ManagedCoordinatorClientOptions {
  /** Factory returning a connected Cap'n Web transport (in-process or WebSocket). */
  readonly createTransport: CoordinatorTransportFactory;
  /** Optional structured logger for connection lifecycle and reconnect telemetry. */
  readonly logger?: Logger;
  /** Initial reconnect delay in milliseconds (defaults to 100 ms). */
  readonly reconnectBaseDelayMs?: number;
  /** Maximum reconnect backoff in milliseconds (defaults to 5,000 ms). */
  readonly reconnectMaxDelayMs?: number;
  /** Optional callback providing current active leases during automatic re-registration. */
  readonly getActiveLeases?: () => WorldRegisterRequest["activeLeases"];
  /** Optional callback invoked when the Coordinator rejects re-registration with {@code EVICTED}. */
  readonly onWorldEvicted?: (reason: string) => void;
}

/** Supervised {@link CoordinatorClient} running Cap'n Web over any transport with reconnect support. */
export class ManagedCoordinatorClient implements CoordinatorClient {
  readonly #options: ManagedCoordinatorClientOptions;
  #transport: CoordinatorRpcTransport | undefined;
  #stub: RpcStub<CoordinatorRpcRoot> | undefined;
  #connectPromise: Promise<RpcStub<CoordinatorRpcRoot>> | undefined;
  #lastRegistration:
    | { readonly request: WorldRegisterRequest; readonly control: WorldControlHandler }
    | undefined;
  #reconnectTimer: NodeJS.Timeout | undefined;
  #reconnectAttempt = 0;
  #closed = false;

  /** Constructs a supervised Cap'n Web client; opens its first session on demand. */
  constructor(options: ManagedCoordinatorClientOptions) {
    this.#options = options;
  }

  /** Returns {@code true} when an active Cap'n Web transport session is currently established. */
  isConnected(): boolean {
    return !this.#closed && this.#stub !== undefined;
  }

  /** Registers or resumes a world instance and remembers its control target for automatic reconnects. */
  async registerWorld(
    request: WorldRegisterRequest,
    control: WorldControlHandler,
  ): Promise<WorldRegisterResult> {
    this.#lastRegistration = { request, control };
    const stub = await this.#ensureStub();
    const controlTarget = new WorldControlRpcTarget(control);
    return stub.registerWorld(request, controlTarget);
  }

  /** Sends a world liveness heartbeat and lease renewal batch. */
  async heartbeatWorld(request: WorldHeartbeatRequest): Promise<WorldHeartbeatResult> {
    const stub = await this.#ensureStub();
    return stub.heartbeatWorld(request);
  }

  /** Updates the world's lifecycle state in the Coordinator directory. */
  async setWorldState(
    worldId: number,
    instanceId: string,
    state: WorldLifecycleState,
  ): Promise<void> {
    const stub = await this.#ensureStub();
    await stub.setWorldState(worldId, instanceId, state);
  }

  /** Cleanly deregisters the world instance from the Coordinator directory. */
  async deregisterWorld(worldId: number, instanceId: string): Promise<void> {
    this.#lastRegistration = undefined;
    const stub = await this.#ensureStub();
    await stub.deregisterWorld(worldId, instanceId);
  }

  /** Authenticates a login, acquires an exclusive lease epoch, and loads the player snapshot. */
  async acquirePlayerSession(request: AcquireSessionRequest): Promise<AcquireSessionResult> {
    const stub = await this.#ensureStub();
    return stub.acquirePlayerSession(request);
  }

  /** Persists a fenced player snapshot checkpoint. */
  async checkpointPlayer(request: CheckpointPlayerRequest): Promise<CheckpointPlayerResult> {
    const stub = await this.#ensureStub();
    return stub.checkpointPlayer(request);
  }

  /** Persists a final fenced snapshot and releases the active player lease. */
  async releasePlayerSession(request: ReleaseSessionRequest): Promise<ReleaseSessionResult> {
    const stub = await this.#ensureStub();
    return stub.releasePlayerSession(request);
  }

  /** Returns the current world directory snapshot for service-23 {@code REQUEST_WORLDLIST}. */
  async listWorlds(clientChecksum: number): Promise<WorldDirectorySnapshot> {
    const stub = await this.#ensureStub();
    return stub.listWorlds(clientChecksum);
  }

  /** Runs service-24 {@code CHECK_WORLD_SUITABILITY} on the Coordinator. */
  async checkWorldSuitability(request: SuitabilityRequest): Promise<SuitabilityResult> {
    const stub = await this.#ensureStub();
    return stub.checkWorldSuitability(request);
  }

  /** Validates date of birth and country for service-20 {@code CREATE_CHECK_DOB}. */
  async checkAccountDob(request: CheckDobRequest): Promise<AccountCreationResult> {
    const stub = await this.#ensureStub();
    return stub.checkAccountDob(request);
  }

  /** Checks username availability for service-21 {@code CREATE_CHECK_NAME}. */
  async checkAccountName(request: CheckNameRequest): Promise<NameCheckResult> {
    const stub = await this.#ensureStub();
    return stub.checkAccountName(request);
  }

  /** Creates a new account for service-22 {@code CREATE_ACCOUNT}. */
  async createAccount(request: CreateAccountRequest): Promise<AccountCreationResult> {
    const stub = await this.#ensureStub();
    return stub.createAccount(request);
  }

  /** Closes the active Cap'n Web session and cancels any scheduled reconnect attempts. */
  async close(): Promise<void> {
    this.#closed = true;
    if (this.#reconnectTimer !== undefined) {
      clearTimeout(this.#reconnectTimer);
      this.#reconnectTimer = undefined;
    }
    const stub = this.#stub;
    const transport = this.#transport;
    this.#stub = undefined;
    this.#transport = undefined;
    this.#connectPromise = undefined;
    if (stub !== undefined) {
      stub[Symbol.dispose]();
    }
    transport?.abort?.(new Error("Coordinator client closed."));
    await Promise.resolve();
  }

  async #ensureStub(): Promise<RpcStub<CoordinatorRpcRoot>> {
    if (this.#closed) {
      throw new Error("CoordinatorClient is closed.");
    }
    if (this.#stub !== undefined) {
      return this.#stub;
    }
    if (this.#connectPromise !== undefined) {
      return this.#connectPromise;
    }
    this.#connectPromise = this.#openSession();
    try {
      return await this.#connectPromise;
    } finally {
      this.#connectPromise = undefined;
    }
  }

  async #openSession(): Promise<RpcStub<CoordinatorRpcRoot>> {
    const transport = await this.#options.createTransport();
    if (this.#closed) {
      transport.abort?.(new Error("Coordinator client closed during connect."));
      throw new Error("CoordinatorClient is closed.");
    }
    const session = new RpcSession<CoordinatorRpcRoot>(transport);
    const stub = session.getRemoteMain();
    this.#transport = transport;
    this.#stub = stub;
    this.#reconnectAttempt = 0;

    stub.onRpcBroken((error: unknown) => {
      if (this.#stub !== stub) {
        return;
      }
      this.#stub = undefined;
      this.#transport = undefined;
      if (this.#closed) {
        return;
      }
      const message = error instanceof Error ? error.message : String(error);
      this.#options.logger?.warn("rpc.broken", "Coordinator Cap'n Web session disconnected.", {
        reason: message,
      });
      if (this.#lastRegistration !== undefined) {
        this.#scheduleReconnect();
      }
    });

    return stub;
  }

  #scheduleReconnect(): void {
    if (this.#closed || this.#reconnectTimer !== undefined) {
      return;
    }
    const baseDelay = this.#options.reconnectBaseDelayMs ?? 100;
    const maxDelay = this.#options.reconnectMaxDelayMs ?? 5_000;
    const delay = Math.min(maxDelay, baseDelay * 2 ** Math.min(this.#reconnectAttempt, 10));
    this.#reconnectAttempt += 1;

    this.#reconnectTimer = setTimeout(() => {
      this.#reconnectTimer = undefined;
      void this.#attemptReconnect();
    }, delay);
  }

  async #attemptReconnect(): Promise<void> {
    if (this.#closed || this.#lastRegistration === undefined) {
      return;
    }
    try {
      const stub = await this.#ensureStub();
      const registration = this.#lastRegistration;
      const refreshedLeases =
        this.#options.getActiveLeases === undefined
          ? registration.request.activeLeases
          : this.#options.getActiveLeases();
      const result = await stub.registerWorld(
        {
          metadata: registration.request.metadata,
          activeLeases: refreshedLeases,
        },
        new WorldControlRpcTarget(registration.control),
      );
      if (!result.accepted) {
        if (result.reason === "EVICTED") {
          this.#options.onWorldEvicted?.(result.message);
        }
        return;
      }
      this.#options.logger?.info("rpc.reconnected", "Re-registered world after RPC reconnect.", {
        world_id: registration.request.metadata.worldId,
        instance_id: registration.request.metadata.instanceId,
      });
    } catch (error) {
      this.#options.logger?.warn("rpc.reconnect_failed", "Coordinator reconnect attempt failed.", {
        error: error instanceof Error ? error.message : String(error),
      });
      this.#scheduleReconnect();
    }
  }
}
