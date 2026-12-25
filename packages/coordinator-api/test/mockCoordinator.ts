import {
  ACCOUNT_CREATION_STATUS,
  LOGIN_STATUS,
  WORLD_FLAGS,
  createDefaultPlayerSnapshot,
} from "@open592/protocol";
import type { WorldDirectorySnapshot, WorldLifecycleState, WorldMetadata } from "@open592/protocol";

import type {
  CoordinatorServiceHandler,
  WorldControlHandler,
  WorldRegisterRequest,
} from "../src/index.ts";

/** Sample world metadata reused across transport parity tests. */
export const SAMPLE_WORLD: WorldMetadata = {
  worldId: 14,
  instanceId: "world-14-inst-a",
  publicHost: "127.0.0.1",
  location: { flagId: 77, name: "United States" },
  flags: WORLD_FLAGS.MEMBERS,
  activity: "Main",
  maxPlayers: 2000,
};

/** Mock Coordinator harness tracking registrations, push controls, and disconnect notifications. */
export interface MockCoordinatorHarness {
  /** Mock Coordinator handler mounted on in-process or WebSocket RPC servers. */
  readonly handler: CoordinatorServiceHandler;
  /** Active Coordinator-to-World control stubs indexed by instance id. */
  readonly controlsByInstance: Map<string, WorldControlHandler>;
  /** Chronological history of received {@code registerWorld} requests. */
  readonly registrationHistory: WorldRegisterRequest[];
  /** Disconnect notifications recorded via {@code onWorldConnectionLost}. */
  readonly lostConnections: Array<{ readonly worldId: number; readonly instanceId: string }>;
  /** Configures whether subsequent {@code registerWorld} calls return {@code EVICTED}. */
  setRejectNextWithEvicted(enabled: boolean): void;
}

/** Creates an in-memory mock Coordinator for transport parity and reconnect tests. */
export function createMockCoordinator(): MockCoordinatorHarness {
  const controlsByInstance = new Map<string, WorldControlHandler>();
  const registrationHistory: WorldRegisterRequest[] = [];
  const lostConnections: Array<{ readonly worldId: number; readonly instanceId: string }> = [];
  let rejectEvicted = false;
  let state: WorldLifecycleState = "ONLINE";
  let playerCount = 0;

  const handler: CoordinatorServiceHandler = {
    registerWorld(request, control) {
      registrationHistory.push(request);
      if (rejectEvicted) {
        return Promise.resolve({
          accepted: false,
          reason: "EVICTED",
          message: "World instance was evicted after heartbeat timeout.",
        });
      }
      controlsByInstance.set(request.metadata.instanceId, control);
      return Promise.resolve({
        accepted: true,
        heartbeatIntervalMs: 5_000,
        leaseTtlMs: 15_000,
      });
    },

    heartbeatWorld(request) {
      playerCount = request.playerCount;
      state = request.state;
      return Promise.resolve({ ok: true, revokedAccountIds: [] });
    },

    setWorldState(_worldId, _instanceId, nextState) {
      state = nextState;
      return Promise.resolve();
    },

    deregisterWorld(_worldId, instanceId) {
      controlsByInstance.delete(instanceId);
      state = "OFFLINE";
      return Promise.resolve();
    },

    acquirePlayerSession(request) {
      if (request.password !== "secret") {
        return Promise.resolve({ ok: false, status: LOGIN_STATUS.INVALID_CREDENTIALS });
      }
      return Promise.resolve({
        ok: true,
        account: {
          accountId: "acct-01",
          usernameNormalized: request.username.toLowerCase(),
          displayName: "Zezima",
          rights: 0,
          playerModLevel: 0,
          isMembersAccount: true,
          isUnder13: false,
          isQuickChatRestricted: false,
          isQuickChatOverride: false,
          isChatMuted: false,
        },
        leaseEpoch: 7,
        saveSeq: 3,
        snapshot: createDefaultPlayerSnapshot(),
      });
    },

    checkpointPlayer(request) {
      if (request.leaseEpoch !== 7) {
        return Promise.resolve({ ok: false, reason: "STALE_LEASE" });
      }
      return Promise.resolve({ ok: true, saveSeq: request.saveSeq });
    },

    releasePlayerSession(request) {
      if (request.leaseEpoch !== 7) {
        return Promise.resolve({ ok: false, reason: "STALE_LEASE" });
      }
      return Promise.resolve({ ok: true });
    },

    listWorlds(): Promise<WorldDirectorySnapshot> {
      return Promise.resolve({
        checksum: 42,
        worlds: [{ metadata: SAMPLE_WORLD, state, playerCount }],
      });
    },

    checkWorldSuitability() {
      return Promise.resolve({ ok: true, worldId: SAMPLE_WORLD.worldId });
    },

    checkAccountDob() {
      return Promise.resolve({ status: ACCOUNT_CREATION_STATUS.OK });
    },

    checkAccountName(request) {
      if (request.username === "taken") {
        return Promise.resolve({
          status: ACCOUNT_CREATION_STATUS.NAME_SUGGESTIONS,
          suggestions: ["taken1", "taken2"],
        });
      }
      return Promise.resolve({ status: ACCOUNT_CREATION_STATUS.OK, suggestions: [] });
    },

    createAccount() {
      return Promise.resolve({ status: ACCOUNT_CREATION_STATUS.OK });
    },

    onWorldConnectionLost(worldId, instanceId) {
      lostConnections.push({ worldId, instanceId });
    },
  };

  return {
    handler,
    controlsByInstance,
    registrationHistory,
    lostConnections,
    setRejectNextWithEvicted(enabled: boolean): void {
      rejectEvicted = enabled;
    },
  };
}
