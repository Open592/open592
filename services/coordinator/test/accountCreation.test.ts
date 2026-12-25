import { describe, expect, it } from "vitest";

import { Logger, MemorySink } from "@open592/logging";
import { ACCOUNT_CREATION_STATUS, LOGIN_STATUS, WORLD_FLAGS } from "@open592/protocol";
import { createSqliteStorage } from "@open592/storage";

import { CoordinatorRuntime } from "../src/index.ts";

function createTestLogger(): Logger {
  return new Logger("coordinator-test", "test", "fatal", {}, [new MemorySink()]);
}

describe("Coordinator account creation (services 20-22) and strict auth", () => {
  it("validates DOB/country, checks username suggestions, creates accounts, and enforces strict scrypt login", async () => {
    const nowMs = Date.UTC(2026, 5, 15);
    const storage = createSqliteStorage({ filename: ":memory:" });
    const runtime = new CoordinatorRuntime({
      storage,
      logger: createTestLogger(),
      authMode: "strict",
      grantDefaultMembership: true,
      sweepIntervalMs: 0,
      now: () => nowMs,
    });
    await runtime.start();
    const { client } = runtime.createInProcessClient();

    try {
      await client.registerWorld(
        {
          metadata: {
            worldId: 1,
            instanceId: "w1",
            publicHost: "127.0.0.1",
            location: { flagId: 77, name: "United States" },
            flags: WORLD_FLAGS.MEMBERS,
            activity: "Main",
            maxPlayers: 2000,
          },
          activeLeases: [],
        },
        { kickPlayer: () => Promise.resolve(), initiateShutdown: () => Promise.resolve() },
      );

      expect(await client.checkAccountDob({ day: 30, month: 2, year: 2000, country: 77 })).toEqual({
        status: ACCOUNT_CREATION_STATUS.DOB_INVALID,
      });
      expect(await client.checkAccountDob({ day: 1, month: 1, year: 2026, country: 77 })).toEqual({
        status: ACCOUNT_CREATION_STATUS.DOB_CURRENT_YEAR,
      });
      expect(await client.checkAccountDob({ day: 1, month: 1, year: 2025, country: 77 })).toEqual({
        status: ACCOUNT_CREATION_STATUS.DOB_LAST_YEAR,
      });
      expect(await client.checkAccountDob({ day: 1, month: 1, year: 2030, country: 77 })).toEqual({
        status: ACCOUNT_CREATION_STATUS.DOB_FUTURE,
      });
      expect(await client.checkAccountDob({ day: 10, month: 4, year: 2000, country: 999 })).toEqual(
        { status: ACCOUNT_CREATION_STATUS.COUNTRY_INVALID },
      );
      expect(await client.checkAccountDob({ day: 10, month: 4, year: 2000, country: 77 })).toEqual({
        status: ACCOUNT_CREATION_STATUS.OK,
      });

      expect(await client.checkAccountName({ username: "hero_one" })).toEqual({
        status: ACCOUNT_CREATION_STATUS.OK,
        suggestions: [],
      });

      expect(
        await client.createAccount({
          username: "hero_one",
          password: "abc",
          email: "hero@example.com",
          day: 10,
          month: 4,
          year: 2000,
          country: 77,
          marketingFlags: 0,
          affiliateId: 0,
          clientIp: "127.0.0.1",
        }),
      ).toEqual({ status: ACCOUNT_CREATION_STATUS.PASSWORD_TOO_SHORT });

      expect(
        await client.createAccount({
          username: "hero_one",
          password: "hero_one99",
          email: "hero@example.com",
          day: 10,
          month: 4,
          year: 2000,
          country: 77,
          marketingFlags: 0,
          affiliateId: 0,
          clientIp: "127.0.0.1",
        }),
      ).toEqual({ status: ACCOUNT_CREATION_STATUS.PASSWORD_TOO_SIMILAR });

      expect(
        await client.createAccount({
          username: "hero_one",
          password: "s3cur3-password",
          email: "hero@example.com",
          day: 10,
          month: 4,
          year: 2016,
          country: 77,
          marketingFlags: 0,
          affiliateId: 0,
          clientIp: "127.0.0.1",
        }),
      ).toEqual({ status: ACCOUNT_CREATION_STATUS.OK });

      const taken = await client.checkAccountName({ username: "HERO ONE" });
      expect(taken.status).toBe(ACCOUNT_CREATION_STATUS.NAME_SUGGESTIONS);
      expect(taken.suggestions.length).toBeGreaterThan(0);

      expect(
        await client.acquirePlayerSession({
          worldId: 1,
          instanceId: "w1",
          username: "hero_one",
          password: "wrong-password",
          isReconnect: false,
          clientIp: "127.0.0.1",
        }),
      ).toEqual({ ok: false, status: LOGIN_STATUS.INVALID_CREDENTIALS });

      const login = await client.acquirePlayerSession({
        worldId: 1,
        instanceId: "w1",
        username: "hero_one",
        password: "s3cur3-password",
        isReconnect: false,
        clientIp: "127.0.0.1",
      });
      expect(login.ok).toBe(true);
      if (!login.ok) {
        throw new Error("Expected strict login to succeed.");
      }
      expect(login.account.isUnder13).toBe(true);
      expect(login.account.isQuickChatRestricted).toBe(true);
    } finally {
      await client.close();
      await runtime.stop();
    }
  });
});
