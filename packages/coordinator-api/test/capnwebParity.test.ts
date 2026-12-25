import { describe, expect, it } from "vitest";

import { ACCOUNT_CREATION_STATUS, LOGIN_STATUS } from "@open592/protocol";

import {
  CoordinatorWebSocketServer,
  createInProcessCoordinatorClient,
  createWebSocketCoordinatorClient,
} from "../src/index.ts";
import type { CoordinatorClient, CoordinatorServiceHandler } from "../src/index.ts";
import { SAMPLE_WORLD, createMockCoordinator } from "./mockCoordinator.ts";

function delayMs(ms: number): Promise<void> {
  return new Promise<void>((resolve) => {
    setTimeout(resolve, ms);
  });
}

async function runCoordinatorParitySuite(
  createClient: (handler: CoordinatorServiceHandler) => Promise<{
    readonly client: CoordinatorClient;
    readonly teardown: () => Promise<void>;
  }>,
): Promise<void> {
  const mock = createMockCoordinator();
  const { client, teardown } = await createClient(mock.handler);
  const kicks: Array<{ readonly accountId: string; readonly reason: string }> = [];
  const shutdowns: Array<{ readonly ticks: number; readonly reason: string }> = [];

  try {
    const reg = await client.registerWorld(
      { metadata: SAMPLE_WORLD, activeLeases: [] },
      {
        kickPlayer(accountId, reason) {
          kicks.push({ accountId, reason });
          return Promise.resolve();
        },
        initiateShutdown(countdownTicks, reason) {
          shutdowns.push({ ticks: countdownTicks, reason });
          return Promise.resolve();
        },
      },
    );
    expect(reg).toEqual({
      accepted: true,
      heartbeatIntervalMs: 5_000,
      leaseTtlMs: 15_000,
    });
    expect(client.isConnected()).toBe(true);

    const hb = await client.heartbeatWorld({
      worldId: 14,
      instanceId: SAMPLE_WORLD.instanceId,
      state: "ONLINE",
      playerCount: 12,
      tickDurationMs: 4.5,
      activeLeases: [],
    });
    expect(hb).toEqual({ ok: true, revokedAccountIds: [] });

    const badLogin = await client.acquirePlayerSession({
      worldId: 14,
      instanceId: SAMPLE_WORLD.instanceId,
      username: "zezima",
      password: "wrong",
      isReconnect: false,
      clientIp: "127.0.0.1",
    });
    expect(badLogin).toEqual({ ok: false, status: LOGIN_STATUS.INVALID_CREDENTIALS });

    const okLogin = await client.acquirePlayerSession({
      worldId: 14,
      instanceId: SAMPLE_WORLD.instanceId,
      username: "zezima",
      password: "secret",
      isReconnect: false,
      clientIp: "127.0.0.1",
    });
    expect(okLogin.ok).toBe(true);
    if (!okLogin.ok) {
      throw new Error("Expected login success.");
    }
    expect(okLogin.leaseEpoch).toBe(7);

    const staleCheckpoint = await client.checkpointPlayer({
      worldId: 14,
      instanceId: SAMPLE_WORLD.instanceId,
      accountId: okLogin.account.accountId,
      leaseEpoch: 6,
      saveSeq: 4,
      reason: "checkpoint",
      snapshot: okLogin.snapshot,
    });
    expect(staleCheckpoint).toEqual({ ok: false, reason: "STALE_LEASE" });

    const validCheckpoint = await client.checkpointPlayer({
      worldId: 14,
      instanceId: SAMPLE_WORLD.instanceId,
      accountId: okLogin.account.accountId,
      leaseEpoch: 7,
      saveSeq: 4,
      reason: "checkpoint",
      snapshot: okLogin.snapshot,
    });
    expect(validCheckpoint).toEqual({ ok: true, saveSeq: 4 });

    const control = mock.controlsByInstance.get(SAMPLE_WORLD.instanceId);
    expect(control).toBeDefined();
    await control?.kickPlayer("acct-01", "admin_kick");
    await control?.initiateShutdown(100, "deploy");
    expect(kicks).toEqual([{ accountId: "acct-01", reason: "admin_kick" }]);
    expect(shutdowns).toEqual([{ ticks: 100, reason: "deploy" }]);

    const directory = await client.listWorlds(0);
    expect(directory.checksum).toBe(42);
    expect(directory.worlds[0]?.playerCount).toBe(12);

    const nameCheck = await client.checkAccountName({ username: "taken" });
    expect(nameCheck).toEqual({
      status: ACCOUNT_CREATION_STATUS.NAME_SUGGESTIONS,
      suggestions: ["taken1", "taken2"],
    });

    const released = await client.releasePlayerSession({
      worldId: 14,
      instanceId: SAMPLE_WORLD.instanceId,
      accountId: okLogin.account.accountId,
      leaseEpoch: 7,
      saveSeq: 5,
      reason: "logout",
      snapshot: okLogin.snapshot,
    });
    expect(released).toEqual({ ok: true });

    await client.setWorldState(14, SAMPLE_WORLD.instanceId, "DRAINING");
    await client.deregisterWorld(14, SAMPLE_WORLD.instanceId);
  } finally {
    await teardown();
  }
}

describe("Cap'n Web CoordinatorClient transport parity", () => {
  it("runs full RPC + bidirectional control flow over InProcessTransport", async () => {
    await runCoordinatorParitySuite((handler) => {
      const connection = createInProcessCoordinatorClient(handler);
      return Promise.resolve({
        client: connection.client,
        teardown: () => connection.client.close(),
      });
    });
  });

  it("runs the exact same contract over WebSocket (ws) with Bearer auth", async () => {
    await runCoordinatorParitySuite(async (handler) => {
      const server = new CoordinatorWebSocketServer({
        host: "127.0.0.1",
        port: 0,
        path: "/rpc",
        authToken: "dev-secret-token",
        handler,
      });
      const port = await server.ready();
      const client = createWebSocketCoordinatorClient({
        url: `ws://127.0.0.1:${port}/rpc`,
        authToken: "dev-secret-token",
      });
      return {
        client,
        teardown: async () => {
          await client.close();
          await server.close();
        },
      };
    });
  });

  it("automatically reconnects, replays active leases, and signals EVICTED when fenced", async () => {
    const mock = createMockCoordinator();
    let evictedMessage: string | undefined;
    const connection = createInProcessCoordinatorClient(mock.handler, {
      reconnectBaseDelayMs: 10,
      reconnectMaxDelayMs: 50,
      getActiveLeases: () => [{ accountId: "acct-01", leaseEpoch: 7 }],
      onWorldEvicted: (message) => {
        evictedMessage = message;
      },
    });

    try {
      const initial = await connection.client.registerWorld(
        { metadata: SAMPLE_WORLD, activeLeases: [] },
        {
          kickPlayer: () => Promise.resolve(),
          initiateShutdown: () => Promise.resolve(),
        },
      );
      expect(initial.accepted).toBe(true);

      connection.getCurrentControls()?.disconnect(new Error("Simulated blip"));
      await delayMs(60);

      expect(mock.lostConnections).toHaveLength(1);
      expect(mock.registrationHistory).toHaveLength(2);
      expect(mock.registrationHistory[1]?.activeLeases).toEqual([
        { accountId: "acct-01", leaseEpoch: 7 },
      ]);
      expect(connection.client.isConnected()).toBe(true);

      mock.setRejectNextWithEvicted(true);
      connection.getCurrentControls()?.disconnect(new Error("Long partition"));
      await delayMs(60);

      expect(evictedMessage).toContain("evicted");
    } finally {
      await connection.client.close();
    }
  });

  it("rejects unauthorized WebSocket RPC connections", async () => {
    const mock = createMockCoordinator();
    const server = new CoordinatorWebSocketServer({
      host: "127.0.0.1",
      port: 0,
      path: "/rpc",
      authToken: "correct-token",
      handler: mock.handler,
    });
    const port = await server.ready();
    const client = createWebSocketCoordinatorClient({
      url: `ws://127.0.0.1:${port}/rpc`,
      authToken: "wrong-token",
    });

    try {
      await expect(client.listWorlds(0)).rejects.toThrow();
    } finally {
      await client.close();
      await server.close();
    }
  });
});
