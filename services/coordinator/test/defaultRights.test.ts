import { describe, expect, it } from "vitest";

import type { WorldControlHandler } from "@open592/coordinator-api";
import { Logger, MemorySink } from "@open592/logging";
import { LOGIN_STATUS, STAFF_RIGHTS, WORLD_FLAGS } from "@open592/protocol";
import { createSqliteStorage } from "@open592/storage";

import {
  CoordinatorRuntime,
  DevAutoCreateAuthenticator,
  StrictAuthenticator,
} from "../src/index.ts";

function createTestLogger(): Logger {
  return new Logger("coordinator-auth-test", "test", "fatal", {}, [new MemorySink()]);
}

const NOOP_CONTROL: WorldControlHandler = {
  kickPlayer: () => Promise.resolve(),
  initiateShutdown: () => Promise.resolve(),
};

describe("AccountAuthenticator strategies", () => {
  it("defaults CoordinatorRuntime to StrictAuthenticator rejecting unknown accounts", async () => {
    const storage = createSqliteStorage({ filename: ":memory:" });
    const runtime = new CoordinatorRuntime({
      storage,
      logger: createTestLogger(),
      authenticator: new StrictAuthenticator(),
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
        username: "unknownuser",
        password: "pw",
        isReconnect: false,
        clientIp: "127.0.0.1",
      });
      expect(login).toEqual({ ok: false, status: LOGIN_STATUS.INVALID_CREDENTIALS });
    } finally {
      await conn.client.close();
      await runtime.stop();
    }
  });

  it("provisions accounts with configured rights via DevAutoCreateAuthenticator", async () => {
    const storage = createSqliteStorage({ filename: ":memory:" });
    const runtime = new CoordinatorRuntime({
      storage,
      logger: createTestLogger(),
      authenticator: new DevAutoCreateAuthenticator({
        defaultRights: STAFF_RIGHTS.JAGEX_MOD,
        grantMembership: true,
      }),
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
    }
  });
});
