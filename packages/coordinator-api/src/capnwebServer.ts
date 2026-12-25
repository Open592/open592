import { RpcSession, RpcTarget } from "capnweb";
import type { RpcStub, RpcTransport } from "capnweb";

import type { WorldDirectorySnapshot, WorldLifecycleState } from "@open592/protocol";

import type {
  CoordinatorRpcTransport,
  CoordinatorServiceHandler,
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
import { WsRpcServer } from "./wsTransport.ts";
import type { WsRpcServerOptions } from "./wsTransport.ts";

/** Internal Cap'n Web {@link RpcTarget} bridging Coordinator push commands to a World handler. */
export class WorldControlRpcTarget extends RpcTarget {
  readonly #handler: WorldControlHandler;

  /** Wraps a {@link WorldControlHandler} so it can be passed by reference over Cap'n Web. */
  constructor(handler: WorldControlHandler) {
    super();
    this.#handler = handler;
  }

  /** Forwards a kick directive from the Coordinator to the local world handler. */
  kickPlayer(accountId: string, reason: string): Promise<void> {
    return this.#handler.kickPlayer(accountId, reason);
  }

  /** Forwards a graceful shutdown countdown directive from the Coordinator to the local world. */
  initiateShutdown(countdownTicks: number, reason: string): Promise<void> {
    return this.#handler.initiateShutdown(countdownTicks, reason);
  }
}

/** Internal Cap'n Web root {@link RpcTarget} exposing Coordinator methods to connected peers. */
export class CoordinatorRpcRoot extends RpcTarget {
  readonly #handler: CoordinatorServiceHandler;
  readonly #onWorldRegistered: (worldId: number, instanceId: string) => void;

  /** Creates a root RPC target delegating to {@code handler}. */
  constructor(
    handler: CoordinatorServiceHandler,
    onWorldRegistered: (worldId: number, instanceId: string) => void,
  ) {
    super();
    this.#handler = handler;
    this.#onWorldRegistered = onWorldRegistered;
  }

  /** Registers or resumes a world instance and retains its bidirectional control stub. */
  async registerWorld(
    request: WorldRegisterRequest,
    control: RpcStub<WorldControlRpcTarget>,
  ): Promise<WorldRegisterResult> {
    const ownedControl = control.dup();
    const controlAdapter: WorldControlHandler = {
      async kickPlayer(accountId: string, reason: string): Promise<void> {
        await ownedControl.kickPlayer(accountId, reason);
      },
      async initiateShutdown(countdownTicks: number, reason: string): Promise<void> {
        await ownedControl.initiateShutdown(countdownTicks, reason);
      },
    };
    const result = await this.#handler.registerWorld(request, controlAdapter);
    if (result.accepted) {
      this.#onWorldRegistered(request.metadata.worldId, request.metadata.instanceId);
    }
    return result;
  }

  /** Records a world liveness heartbeat and renews its active player leases. */
  heartbeatWorld(request: WorldHeartbeatRequest): Promise<WorldHeartbeatResult> {
    return this.#handler.heartbeatWorld(request);
  }

  /** Updates a world's lifecycle state in the directory. */
  setWorldState(worldId: number, instanceId: string, state: WorldLifecycleState): Promise<void> {
    return this.#handler.setWorldState(worldId, instanceId, state);
  }

  /** Removes a cleanly shut down world from the directory. */
  deregisterWorld(worldId: number, instanceId: string): Promise<void> {
    return this.#handler.deregisterWorld(worldId, instanceId);
  }

  /** Acquires an exclusive player session lease and returns the saved snapshot. */
  acquirePlayerSession(request: AcquireSessionRequest): Promise<AcquireSessionResult> {
    return this.#handler.acquirePlayerSession(request);
  }

  /** Persists a fenced mid-session player checkpoint. */
  checkpointPlayer(request: CheckpointPlayerRequest): Promise<CheckpointPlayerResult> {
    return this.#handler.checkpointPlayer(request);
  }

  /** Commits a final fenced player snapshot and releases the active session lease. */
  releasePlayerSession(request: ReleaseSessionRequest): Promise<ReleaseSessionResult> {
    return this.#handler.releasePlayerSession(request);
  }

  /** Lists all known worlds for service-23 {@code REQUEST_WORLDLIST}. */
  listWorlds(clientChecksum: number): Promise<WorldDirectorySnapshot> {
    return this.#handler.listWorlds(clientChecksum);
  }

  /** Resolves an eligible destination world for service-24 {@code CHECK_WORLD_SUITABILITY}. */
  checkWorldSuitability(request: SuitabilityRequest): Promise<SuitabilityResult> {
    return this.#handler.checkWorldSuitability(request);
  }

  /** Validates date of birth and country for service-20 {@code CREATE_CHECK_DOB}. */
  checkAccountDob(request: CheckDobRequest): Promise<AccountCreationResult> {
    return this.#handler.checkAccountDob(request);
  }

  /** Checks username availability and returns suggestions for service-21 {@code CREATE_CHECK_NAME}. */
  checkAccountName(request: CheckNameRequest): Promise<NameCheckResult> {
    return this.#handler.checkAccountName(request);
  }

  /** Creates a new account for service-22 {@code CREATE_ACCOUNT}. */
  createAccount(request: CreateAccountRequest): Promise<AccountCreationResult> {
    return this.#handler.createAccount(request);
  }
}

/** Handle returned by {@link attachCoordinatorRpcSession} for draining an active session. */
export interface CoordinatorRpcSessionHandle {
  /** Waits for all in-flight RPC calls on this server session to finish. */
  drain(): Promise<void>;
}

/** Attaches a Cap'n Web server session exposing {@code handler} onto {@code transport}. */
export function attachCoordinatorRpcSession(
  transport: CoordinatorRpcTransport,
  handler: CoordinatorServiceHandler,
): CoordinatorRpcSessionHandle {
  let registeredWorld: { readonly worldId: number; readonly instanceId: string } | undefined;
  const root = new CoordinatorRpcRoot(handler, (worldId, instanceId) => {
    registeredWorld = { worldId, instanceId };
  });

  const wrappedTransport: RpcTransport = {
    encodingLevel: "string",
    send(message: string): void | Promise<void> {
      return transport.send(message);
    },
    receive(): Promise<string> {
      return transport.receive().catch((error: unknown) => {
        if (registeredWorld !== undefined && handler.onWorldConnectionLost !== undefined) {
          handler.onWorldConnectionLost(registeredWorld.worldId, registeredWorld.instanceId);
        }
        throw error;
      });
    },
    abort(reason: unknown): void {
      transport.abort?.(reason);
    },
  };

  const session = new RpcSession(wrappedTransport, root);
  return {
    drain(): Promise<void> {
      return session.drain();
    },
  };
}

/** Options for hosting a Coordinator Cap'n Web WebSocket server. */
export interface CoordinatorWebSocketServerOptions extends Omit<
  WsRpcServerOptions,
  "onConnection"
> {
  /** Authoritative Coordinator handler backing incoming RPC sessions. */
  readonly handler: CoordinatorServiceHandler;
}

/** Hosts a Coordinator over WebSocket using Cap'n Web, compatible with Worlds and browser consoles. */
export class CoordinatorWebSocketServer {
  readonly #wsServer: WsRpcServer;

  /** Creates and starts a Cap'n Web WebSocket server serving {@code options.handler}. */
  constructor(options: CoordinatorWebSocketServerOptions) {
    this.#wsServer = new WsRpcServer({
      ...(options.host === undefined ? {} : { host: options.host }),
      ...(options.port === undefined ? {} : { port: options.port }),
      ...(options.server === undefined ? {} : { server: options.server }),
      ...(options.path === undefined ? {} : { path: options.path }),
      ...(options.authToken === undefined ? {} : { authToken: options.authToken }),
      onConnection: (transport: CoordinatorRpcTransport) => {
        attachCoordinatorRpcSession(transport, options.handler);
      },
    });
  }

  /** Resolves with the bound TCP port once the WebSocket server is accepting connections. */
  ready(): Promise<number> {
    return this.#wsServer.ready();
  }

  /** Bound TCP port for this Coordinator WebSocket server. */
  get port(): number {
    return this.#wsServer.port;
  }

  /** Closes all connected WebSocket clients and shuts down the listener. */
  close(): Promise<void> {
    return this.#wsServer.close();
  }
}
