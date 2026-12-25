import { describe, expect, it } from "vitest";

import { CoordinatorRuntime } from "@open592/coordinator";
import { Logger, MemorySink } from "@open592/logging";
import { DEV_RSA_KEYPAIR } from "@open592/protocol";
import { createSqliteStorage } from "@open592/storage";
import { runStandaloneWorld } from "@open592/world";

import { startMultiWorldServer } from "../src/multiWorldMain.ts";
import { attemptWorldLogin } from "./helpers/worldSessionClient.ts";

function createTestLogger(): Logger {
  return new Logger("topology-test", "test", "fatal", {}, [new MemorySink()]);
}

describe("Standalone World process and multi-world CLI runner", () => {
  it("connects runStandaloneWorld to CoordinatorRuntime over authenticated WebSocket RPC", async () => {
    const coordinator = new CoordinatorRuntime({
      storage: createSqliteStorage({ filename: ":memory:" }),
      sweepIntervalMs: 0,
      heartbeatIntervalMs: 0,
      rpcServer: { host: "127.0.0.1", port: 0, authToken: "topo-secret" },
      logger: createTestLogger(),
    });
    const coordInfo = await coordinator.start();
    const standalone = await runStandaloneWorld({
      OPEN592_WORLD_ID: "7",
      OPEN592_HOST: "127.0.0.1",
      OPEN592_GAME_PORT: "0",
      OPEN592_COORDINATOR_URL: `ws://127.0.0.1:${coordInfo.rpcPort}/rpc`,
      OPEN592_COORDINATOR_TOKEN: "topo-secret",
      OPEN592_LOG_LEVEL: "fatal",
      OPEN592_LOG_FORMAT: "json",
    });

    try {
      expect(
        coordinator.service.directory.snapshot().worlds.map((w) => w.metadata.worldId),
      ).toEqual([7]);
      const login = await attemptWorldLogin(standalone.runtime.gamePort, "solo", "pass");
      expect(login.ok).toBe(true);
      if (login.ok) {
        login.session.sock.destroy();
      }
    } finally {
      await standalone.stop("test");
      await coordinator.stop();
    }
  });

  it("boots and tears down startMultiWorldServer cleanly with ephemeral ports", async () => {
    const running = await startMultiWorldServer({
      host: "127.0.0.1",
      publicHost: "127.0.0.1",
      httpPort: 0,
      modeWhere: 2,
      sweepIntervalMs: 0,
      heartbeatIntervalMs: 0,
      rsaKeyPair: DEV_RSA_KEYPAIR,
      worlds: [
        { worldId: 1, port: 0, flags: 1, activity: "Members" },
        { worldId: 2, port: 0, flags: 0, activity: "Free" },
      ],
    });
    try {
      expect(running.runtime.worlds.length).toBe(2);
      const login = await attemptWorldLogin(running.runtime.worlds[0]?.gamePort ?? 0, "dev", "pw");
      expect(login.ok).toBe(true);
      if (login.ok) {
        login.session.sock.destroy();
      }
    } finally {
      await running.stop("test");
    }
  });
});
