import fs from "node:fs";
import os from "node:os";
import path from "node:path";
import { afterEach, describe, expect, it } from "vitest";

import { DevAutoCreateAuthenticator, StrictAuthenticator } from "@open592/coordinator";
import { Logger, MemorySink } from "@open592/logging";
import {
  ACCOUNT_CREATION_STATUS,
  DEV_RSA_KEYPAIR,
  LOGIN_STATUS,
  MODE_WHERE,
  PacketBuffer,
  SERVER_OPCODES,
  WORLD_FLAGS,
} from "@open592/protocol";
import { ConnectionClosedError, LOBBY_LOGIN_STATUS, WORLD_LOGIN_STATUS } from "@open592/world";

import { ClusterRuntime } from "../src/clusterRuntime.ts";
import {
  probeCheckDob,
  probeCheckName,
  probeCreateAccount,
  probeLobbyLogin,
  probeWorldList,
} from "./helpers/accountAndLobbyClient.ts";
import {
  attemptWorldLogin,
  drainUntilOpcode,
  sendLogoutClick,
  sendWalkScene,
} from "./helpers/worldSessionClient.ts";

const tempDirs: string[] = [];
const TWO_TEST_WORLDS = [
  { worldId: 1, port: 0, flags: WORLD_FLAGS.MEMBERS, activity: "Members" },
  { worldId: 2, port: 0, flags: WORLD_FLAGS.NONE, activity: "Free" },
] as const;
const BASE_CLUSTER = {
  host: "127.0.0.1",
  publicHost: "127.0.0.1",
  httpPort: 0,
  sweepIntervalMs: 0,
  heartbeatIntervalMs: 0,
  rsaKeyPair: DEV_RSA_KEYPAIR,
  authenticator: new DevAutoCreateAuthenticator(),
  worlds: TWO_TEST_WORLDS,
} as const;

function createTestLogger(): Logger {
  return new Logger("multi-world-test", "test", "fatal", {}, [new MemorySink()]);
}

function flushMicrotasks(ms = 40): Promise<void> {
  return new Promise((resolve) => {
    setTimeout(resolve, ms);
  });
}

afterEach(() => {
  while (tempDirs.length > 0) {
    const dir = tempDirs.pop();
    if (dir !== undefined) {
      fs.rmSync(dir, { recursive: true, force: true });
    }
  }
});

describe("Multi-world Coordinator, WorldRuntime, account creation, hopping, drain, and fencing", () => {
  it("rewrites jav_config.ws for WTQA and handles services 20-22 + strict authentication", async () => {
    const clientDir = fs.mkdtempSync(path.join(os.tmpdir(), "open592-wtqa-"));
    tempDirs.push(clientDir);
    fs.writeFileSync(
      path.join(clientDir, "jav_config.ws"),
      "codebase=http://old:8000/\nparam=modewhere=0\nparam=worldid=14\n",
      "latin1",
    );

    const cluster = new ClusterRuntime(
      {
        ...BASE_CLUSTER,
        clientFilesDir: clientDir,
        authenticator: new StrictAuthenticator(),
        modeWhere: MODE_WHERE.WTQA,
      },
      createTestLogger(),
    );

    const started = await cluster.start(60_000);
    const port1 = started.worlds[0]?.gamePort ?? 0;
    const port2 = started.worlds[1]?.gamePort ?? 0;
    try {
      const cfg = await (await fetch(`http://127.0.0.1:${started.httpPort}/jav_config.ws`)).text();
      expect(cfg).toContain("param=modewhere=2");
      expect(cfg).toContain("param=worldid=1");

      expect(await probeCheckDob(port1, 1, 1, 2099, 77)).toBe(ACCOUNT_CREATION_STATUS.DOB_FUTURE);
      expect(await probeCheckDob(port1, 15, 6, 1995, 77)).toBe(ACCOUNT_CREATION_STATUS.OK);
      expect((await probeCheckName(port1, "alice")).status).toBe(ACCOUNT_CREATION_STATUS.OK);

      const created = await probeCreateAccount(port1, {
        username: "alice",
        password: "secret",
        email: "alice@example.com",
        day: 15,
        month: 6,
        year: 1995,
        country: 77,
      });
      expect(created).toBe(ACCOUNT_CREATION_STATUS.OK);

      const dupName = await probeCheckName(port1, "alice");
      expect(dupName.status).toBe(ACCOUNT_CREATION_STATUS.NAME_SUGGESTIONS);
      expect(dupName.suggestions.length).toBeGreaterThan(0);

      const badPass = await attemptWorldLogin(port1, "alice", "wrong");
      expect(badPass.ok).toBe(false);
      if (!badPass.ok) {
        expect(badPass.status).toBe(WORLD_LOGIN_STATUS.BAD_CREDENTIALS);
      }

      const membersGate = await attemptWorldLogin(port1, "alice", "secret");
      expect(membersGate).toEqual({ ok: false, status: LOGIN_STATUS.MEMBERS_REQUIRED });

      const goodLogin = await attemptWorldLogin(port2, "alice", "secret");
      expect(goodLogin.ok).toBe(true);
      if (goodLogin.ok) {
        goodLogin.session.sock.destroy();
      }
    } finally {
      await cluster.stop();
    }
  });

  for (const transport of ["in-process", "ws"] as const) {
    it(`supports world list, lobby redirect, double-login block, and world hopping over ${transport} RPC`, async () => {
      const cluster = new ClusterRuntime(
        {
          ...BASE_CLUSTER,
          transport,
          ...(transport === "ws" ? { rpcAuthToken: "dev-secret" } : {}),
        },
        createTestLogger(),
      );

      const started = await cluster.start(60_000);
      const port1 = started.worlds[0]?.gamePort ?? 0;
      const port2 = started.worlds[1]?.gamePort ?? 0;
      const world1 = cluster.getWorld(1);
      const world2 = cluster.getWorld(2);

      try {
        const fullList = await probeWorldList(port1, 0);
        expect(fullList.metadataIncluded).toBe(1);
        expect(fullList.checksum).toBeDefined();
        expect(fullList.playerCounts.get(1)).toBe(0);
        expect(fullList.playerCounts.get(2)).toBe(0);

        const deltaList = await probeWorldList(port1, fullList.checksum ?? 0);
        expect(deltaList.metadataIncluded).toBe(0);

        const lobby = await probeLobbyLogin(port1, "hopper", "pass");
        expect(lobby.status).toBe(LOBBY_LOGIN_STATUS.REDIRECT_WORLD);
        expect([1, 2]).toContain(lobby.worldId);

        const w1Login = await attemptWorldLogin(port1, "hopper", "pass");
        expect(w1Login.ok).toBe(true);
        if (!w1Login.ok) {
          return;
        }

        const dupLogin = await attemptWorldLogin(port2, "hopper", "pass");
        expect(dupLogin.ok).toBe(false);
        if (!dupLogin.ok) {
          expect(dupLogin.status).toBe(WORLD_LOGIN_STATUS.ALREADY_LOGGED_IN);
        }

        sendWalkScene(w1Login.session, 3225, 3218, false);
        await flushMicrotasks();
        world1?.world.tick();
        world1?.world.tick();
        world1?.world.tick();
        await drainUntilOpcode(
          w1Login.session.stream,
          w1Login.session.decode,
          SERVER_OPCODES.PLAYER_INFO,
        );
        expect(world1?.world.sessions()[0]?.x).toBe(3225);

        sendLogoutClick(w1Login.session);
        const logoutPkt = await drainUntilOpcode(
          w1Login.session.stream,
          w1Login.session.decode,
          SERVER_OPCODES.LOGOUT,
        );
        expect(logoutPkt.length).toBe(0);
        await expect(w1Login.session.stream.readExact(1)).rejects.toThrow(ConnectionClosedError);

        const w2Login = await attemptWorldLogin(port2, "hopper", "pass");
        expect(w2Login.ok).toBe(true);
        if (w2Login.ok) {
          expect(world2?.world.sessions()[0]?.x).toBe(3225);
          expect(world2?.world.sessions()[0]?.z).toBe(3218);
          w2Login.session.sock.destroy();
        }
      } finally {
        await cluster.stop();
      }
    });
  }

  it("handles periodic checkpoint crash recovery, hop-block, self-fencing, ops kick, and graceful drain", async () => {
    let nowMs = 1_700_000_000_000;
    const cluster = new ClusterRuntime(
      {
        ...BASE_CLUSTER,
        checkpointIntervalTicks: 2,
        leaseTtlMs: 10_000,
        evictionHopBlockMs: 5_000,
        now: () => nowMs,
      },
      createTestLogger(),
    );

    const started = await cluster.start(50);
    const port1 = started.worlds[0]?.gamePort ?? 0;
    const port2 = started.worlds[1]?.gamePort ?? 0;
    const world1 = cluster.getWorld(1);
    const world2 = cluster.getWorld(2);

    try {
      const loginW2 = await attemptWorldLogin(port2, "victim", "pass");
      expect(loginW2.ok).toBe(true);
      if (!loginW2.ok) {
        return;
      }
      sendWalkScene(loginW2.session, 3224, 3218, false);
      await flushMicrotasks(250);
      expect(world2?.world.sessions()[0]?.x).toBe(3224);

      nowMs += 12_000;
      await world1?.sendHeartbeat();
      const evicted = await cluster.coordinator.service.sweepExpiredWorlds();
      expect(evicted.some((w) => w.worldId === 2)).toBe(true);

      const duringHopBlock = await attemptWorldLogin(port1, "victim", "pass");
      expect(duringHopBlock.ok).toBe(false);
      if (!duringHopBlock.ok) {
        expect(duringHopBlock.status).toBe(WORLD_LOGIN_STATUS.TRANSFER_WAIT);
        expect(duringHopBlock.extraByte).toBeGreaterThanOrEqual(1);
      }

      await world2?.sendHeartbeat();
      expect(world2?.state).toBe("OFFLINE");
      expect(world2?.world.playerCount).toBe(0);
      loginW2.session.sock.destroy();

      nowMs += 6_000;
      await world1?.sendHeartbeat();
      const recovered = await attemptWorldLogin(port1, "victim", "pass");
      expect(recovered.ok).toBe(true);
      if (!recovered.ok) {
        return;
      }
      expect(world1?.world.sessions()[0]?.x).toBe(3224);

      const accountId = world1?.world.sessions()[0]?.accountId ?? "";
      expect(await cluster.coordinator.service.kickPlayer(accountId, "ops-test")).toBe(true);
      await drainUntilOpcode(
        recovered.session.stream,
        recovered.session.decode,
        SERVER_OPCODES.LOGOUT,
      );
      await expect(recovered.session.stream.readExact(1)).rejects.toThrow(ConnectionClosedError);

      const drainLogin = await attemptWorldLogin(port1, "victim", "pass");
      expect(drainLogin.ok).toBe(true);
      if (!drainLogin.ok) {
        return;
      }
      expect(await cluster.coordinator.service.initiateWorldShutdown(1, 3, "update")).toBe(true);
      const rebootBody = await drainUntilOpcode(
        drainLogin.session.stream,
        drainLogin.session.decode,
        SERVER_OPCODES.UPDATE_REBOOT_TIMER,
      );
      expect(new PacketBuffer(rebootBody).g2()).toBe(3);
      await drainUntilOpcode(
        drainLogin.session.stream,
        drainLogin.session.decode,
        SERVER_OPCODES.LOGOUT,
      );
      await expect(drainLogin.session.stream.readExact(1)).rejects.toThrow(ConnectionClosedError);
      await flushMicrotasks(100);
      expect(world1?.state).toBe("OFFLINE");
    } finally {
      await cluster.stop();
    }
  });
});
