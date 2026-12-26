import { describe, expect, it } from "vitest";

import { createWebSocketCoordinatorClient } from "@open592/coordinator-api";
import type { WorldControlHandler } from "@open592/coordinator-api";
import { Logger, MemorySink } from "@open592/logging";
import { LOGIN_STATUS, WORLD_FLAGS } from "@open592/protocol";
import type { WorldMetadata } from "@open592/protocol";
import { createSqliteStorage } from "@open592/storage";

import { CoordinatorRuntime, DevAutoCreateAuthenticator } from "../src/index.ts";

function createTestLogger(): Logger {
  return new Logger("coordinator-test", "test", "fatal", {}, [new MemorySink()]);
}

function makeWorld(worldId: number, instanceId: string, flags: number): WorldMetadata {
  return {
    worldId,
    instanceId,
    publicHost: `world${worldId}.local`,
    location: { flagId: 77, name: "United States" },
    flags,
    activity: flags === WORLD_FLAGS.MEMBERS ? "Members" : "Free",
    maxPlayers: 2000,
  };
}

describe("Coordinator multi-world leasing, suitability, failover, and WebSocket runtime", () => {
  it("coordinates two worlds, prevents double login, supports clean hops and same-world reconnect", async () => {
    let clockMs = 100_000;
    const storage = createSqliteStorage({ filename: ":memory:" });
    const runtime = new CoordinatorRuntime({
      storage,
      logger: createTestLogger(),
      authenticator: new DevAutoCreateAuthenticator(),
      leaseTtlMs: 15_000,
      evictionHopBlockMs: 10_000,
      sweepIntervalMs: 0,
      now: () => clockMs,
    });
    await runtime.start();

    const w1Conn = runtime.createInProcessClient();
    const w2Conn = runtime.createInProcessClient();
    const w1Kicks: string[] = [];
    const w2Shutdowns: number[] = [];
    const w1Control: WorldControlHandler = {
      kickPlayer(accountId) {
        w1Kicks.push(accountId);
        return Promise.resolve();
      },
      initiateShutdown: () => Promise.resolve(),
    };
    const w2Control: WorldControlHandler = {
      kickPlayer: () => Promise.resolve(),
      initiateShutdown(ticks) {
        w2Shutdowns.push(ticks);
        return Promise.resolve();
      },
    };

    try {
      const w1 = makeWorld(1, "w1-a", WORLD_FLAGS.MEMBERS);
      const w2 = makeWorld(2, "w2-a", WORLD_FLAGS.NONE);
      expect(
        (await w1Conn.client.registerWorld({ metadata: w1, activeLeases: [] }, w1Control)).accepted,
      ).toBe(true);
      expect(
        (await w2Conn.client.registerWorld({ metadata: w2, activeLeases: [] }, w2Control)).accepted,
      ).toBe(true);

      await w1Conn.client.heartbeatWorld({
        worldId: 1,
        instanceId: "w1-a",
        state: "ONLINE",
        playerCount: 50,
        tickDurationMs: 2,
        activeLeases: [],
      });
      await w2Conn.client.heartbeatWorld({
        worldId: 2,
        instanceId: "w2-a",
        state: "ONLINE",
        playerCount: 10,
        tickDurationMs: 1,
        activeLeases: [],
      });

      const suitable = await w1Conn.client.checkWorldSuitability({
        username: "alice",
        password: "pw",
        clientIp: "127.0.0.1",
      });
      expect(suitable).toEqual({ ok: true, worldId: 2 });

      const login1 = await w1Conn.client.acquirePlayerSession({
        worldId: 1,
        instanceId: "w1-a",
        username: "alice",
        password: "pw",
        isReconnect: false,
        clientIp: "127.0.0.1",
      });
      expect(login1.ok).toBe(true);
      if (!login1.ok) {
        throw new Error("Expected login on world 1.");
      }
      expect(login1.leaseEpoch).toBe(1);

      const doubleLogin = await w2Conn.client.acquirePlayerSession({
        worldId: 2,
        instanceId: "w2-a",
        username: "alice",
        password: "pw",
        isReconnect: false,
        clientIp: "127.0.0.1",
      });
      expect(doubleLogin).toEqual({ ok: false, status: LOGIN_STATUS.ALREADY_LOGGED_IN });

      const reconnect = await w1Conn.client.acquirePlayerSession({
        worldId: 1,
        instanceId: "w1-a",
        username: "alice",
        password: "pw",
        isReconnect: true,
        clientIp: "127.0.0.1",
      });
      expect(reconnect.ok).toBe(true);
      if (reconnect.ok) {
        expect(reconnect.leaseEpoch).toBe(1);
      }

      expect(await runtime.service.kickPlayer(login1.account.accountId, "ops_kick")).toBe(true);
      expect(w1Kicks).toEqual([login1.account.accountId]);
      expect(await runtime.service.initiateWorldShutdown(2, 60, "deploy")).toBe(true);
      expect(w2Shutdowns).toEqual([60]);

      const moved = { ...login1.snapshot, x: 3255, z: 3240 };
      const released = await w1Conn.client.releasePlayerSession({
        worldId: 1,
        instanceId: "w1-a",
        accountId: login1.account.accountId,
        leaseEpoch: 1,
        saveSeq: 1,
        reason: "logout",
        snapshot: moved,
      });
      expect(released).toEqual({ ok: true });

      const hop = await w2Conn.client.acquirePlayerSession({
        worldId: 2,
        instanceId: "w2-a",
        username: "alice",
        password: "pw",
        isReconnect: false,
        clientIp: "127.0.0.1",
      });
      expect(hop.ok).toBe(true);
      if (!hop.ok) {
        throw new Error("Expected clean world hop to world 2.");
      }
      expect(hop.leaseEpoch).toBe(2);
      expect(hop.snapshot.x).toBe(3255);
      expect(hop.snapshot.z).toBe(3240);

      clockMs += 20_000;
      await w1Conn.client.heartbeatWorld({
        worldId: 1,
        instanceId: "w1-a",
        state: "ONLINE",
        playerCount: 0,
        tickDurationMs: 1,
        activeLeases: [],
      });

      const evicted = await runtime.service.sweepExpiredWorlds();
      expect(evicted).toEqual([{ worldId: 2, instanceId: "w2-a" }]);

      const hopBlocked = await w1Conn.client.acquirePlayerSession({
        worldId: 1,
        instanceId: "w1-a",
        username: "alice",
        password: "pw",
        isReconnect: false,
        clientIp: "127.0.0.1",
      });
      expect(hopBlocked).toEqual({
        ok: false,
        status: LOGIN_STATUS.TRANSFER_WAIT,
        hopBlockSeconds: 10,
      });

      clockMs += 11_000;
      const failover = await w1Conn.client.acquirePlayerSession({
        worldId: 1,
        instanceId: "w1-a",
        username: "alice",
        password: "pw",
        isReconnect: false,
        clientIp: "127.0.0.1",
      });
      expect(failover.ok).toBe(true);
      if (failover.ok) {
        expect(failover.leaseEpoch).toBe(3);
      }

      const staleSave = await w2Conn.client.checkpointPlayer({
        worldId: 2,
        instanceId: "w2-a",
        accountId: login1.account.accountId,
        leaseEpoch: 2,
        saveSeq: 2,
        reason: "checkpoint",
        snapshot: { ...moved, x: 3100 },
      });
      expect(staleSave).toEqual({ ok: false, reason: "STALE_LEASE" });

      const evictedReconnect = await w2Conn.client.registerWorld(
        { metadata: w2, activeLeases: [] },
        w2Control,
      );
      expect(evictedReconnect.accepted).toBe(false);
      if (!evictedReconnect.accepted) {
        expect(evictedReconnect.reason).toBe("EVICTED");
      }
    } finally {
      await w1Conn.client.close();
      await w2Conn.client.close();
      await runtime.stop();
    }
  });

  it("serves /healthz and authenticated Cap'n Web WebSocket RPC over CoordinatorRuntime", async () => {
    const storage = createSqliteStorage({ filename: ":memory:" });
    const runtime = new CoordinatorRuntime({
      storage,
      logger: createTestLogger(),
      sweepIntervalMs: 0,
      rpcServer: {
        host: "127.0.0.1",
        port: 0,
        path: "/rpc",
        authToken: "coord-secret",
      },
    });
    const info = await runtime.start();
    expect(info.rpcPort).toBeDefined();
    const port = info.rpcPort ?? 0;

    const wsClient = createWebSocketCoordinatorClient({
      url: `ws://127.0.0.1:${port}/rpc`,
      authToken: "coord-secret",
    });

    try {
      const reg = await wsClient.registerWorld(
        { metadata: makeWorld(14, "w14-ws", WORLD_FLAGS.MEMBERS), activeLeases: [] },
        { kickPlayer: () => Promise.resolve(), initiateShutdown: () => Promise.resolve() },
      );
      expect(reg.accepted).toBe(true);

      const healthRes = await fetch(`http://127.0.0.1:${port}/healthz`);
      expect(healthRes.status).toBe(200);
      const healthBody: unknown = await healthRes.json();
      expect(healthBody).toMatchObject({ status: "ok", worldCount: 1 });

      const directory = await wsClient.listWorlds(0);
      expect(directory.worlds).toHaveLength(1);
      expect(directory.worlds[0]?.metadata.worldId).toBe(14);
    } finally {
      await wsClient.close();
      await runtime.stop();
    }
  });
});
