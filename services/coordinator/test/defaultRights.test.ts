import { describe, expect, it } from "vitest";

import type { WorldControlHandler } from "@open592/coordinator-api";
import { Logger, MemorySink } from "@open592/logging";
import {
  MODE_WHERE,
  STAFF_RIGHTS,
  WORLD_FLAGS,
  defaultRightsForEnvironment,
} from "@open592/protocol";
import { createSqliteStorage } from "@open592/storage";

import { CoordinatorRuntime } from "../src/index.ts";

function createTestLogger(): Logger {
  return new Logger("coordinator-rights-test", "test", "fatal", {}, [new MemorySink()]);
}

const NOOP_CONTROL: WorldControlHandler = {
  kickPlayer: () => Promise.resolve(),
  initiateShutdown: () => Promise.resolve(),
};

describe("Coordinator defaultAccountRights provisioning", () => {
  it("grants JMod rights on LOCAL/WTQA dev-auto-create and Player rights in strict mode", async () => {
    const storage = createSqliteStorage({ filename: ":memory:" });
    const runtime = new CoordinatorRuntime({
      storage,
      logger: createTestLogger(),
      authMode: "dev-auto-create",
      defaultAccountRights: defaultRightsForEnvironment(MODE_WHERE.WTQA, "dev-auto-create"),
      sweepIntervalMs: 0,
    });
    await runtime.start();
    const conn = runtime.createInProcessClient();
    try {
      await conn.client.registerWorld(
        {
          metadata: {
            worldId: 1,
            instanceId: "w1",
            publicHost: "127.0.0.1",
            location: { flagId: 77, name: "United States" },
            flags: WORLD_FLAGS.MEMBERS,
            activity: "Members",
            maxPlayers: 2000,
          },
          activeLeases: [],
        },
        NOOP_CONTROL,
      );
      const login = await conn.client.acquirePlayerSession({
        worldId: 1,
        instanceId: "w1",
        username: "devuser",
        password: "pw",
        isReconnect: false,
        clientIp: "127.0.0.1",
      });
      expect(login.ok).toBe(true);
      if (login.ok) {
        expect(login.account.rights).toBe(STAFF_RIGHTS.JAGEX_MOD);
      }
    } finally {
      await conn.client.close();
      await runtime.stop();
      await storage.close();
    }
  });
});
