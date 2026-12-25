import { mkdtempSync, rmSync } from "node:fs";
import os from "node:os";
import path from "node:path";
import process from "node:process";
import { describe, expect, it } from "vitest";

import { createDefaultPlayerSnapshot } from "@open592/protocol";

import {
  createPostgresStorage,
  createSqliteStorage,
  generateUuidV7,
  hashPassword,
  verifyPassword,
} from "../src/index.ts";
import type { Open592Storage } from "../src/index.ts";

function runStorageContractSuite(
  label: string,
  createTarget: () => Promise<{
    readonly storage: Open592Storage;
    readonly cleanup: () => Promise<void>;
  }>,
): void {
  describe(`Open592Storage contract (${label})`, () => {
    it("applies migrations idempotently and provisions accounts with initial Lumbridge saves", async () => {
      const { storage, cleanup } = await createTarget();
      try {
        expect(await storage.migrate(1_000)).toEqual([1]);
        expect(await storage.migrate(2_000)).toEqual([]);

        const created = await storage.accounts.createAccount({
          username: "  Zezima 1  ",
          password: "hunter2",
          email: "zezima@example.com",
          nowMs: 10_000,
        });
        expect(created.ok).toBe(true);
        if (!created.ok) {
          throw new Error("Expected account creation to succeed.");
        }
        expect(created.account.usernameNormalized).toBe("zezima_1");
        expect(created.account.displayName).toBe("Zezima 1");
        expect(await verifyPassword("hunter2", created.account.passwordHash)).toBe(true);
        expect(await verifyPassword("wrong", created.account.passwordHash)).toBe(false);

        const duplicate = await storage.accounts.createAccount({
          username: "ZEZIMA_1",
          password: "other",
          nowMs: 11_000,
        });
        expect(duplicate).toEqual({ ok: false, reason: "USERNAME_TAKEN" });

        expect(await storage.accounts.isUsernameAvailable("zezima_1")).toBe(false);
        expect(await storage.accounts.isUsernameAvailable("durial321")).toBe(true);

        const suggestions = await storage.accounts.suggestAvailableUsernames("zezima_1", 3);
        expect(suggestions).toHaveLength(3);
        expect(suggestions).not.toContain("zezima_1");

        const initialSave = await storage.saves.loadByAccountId(created.account.id);
        expect(initialSave?.saveSeq).toBe(0);
        expect(initialSave?.snapshot.x).toBe(3222);
        expect(initialSave?.snapshot.z).toBe(3218);

        const updated = await storage.accounts.updateModeration(
          created.account.id,
          { rights: 2, memberUntilMs: 999_999 },
          12_000,
        );
        expect(updated).toBe(true);
        const reloaded = await storage.accounts.findById(created.account.id);
        expect(reloaded?.rights).toBe(2);
        expect(reloaded?.memberUntilMs).toBe(999_999);
      } finally {
        await cleanup();
      }
    });

    it("enforces exclusive leases, hop-block cooldowns, and split-brain leaseEpoch fencing", async () => {
      const { storage, cleanup } = await createTarget();
      try {
        await storage.migrate(1_000);
        const created = await storage.accounts.createAccount({
          username: "alice",
          password: "pw",
          nowMs: 1_000,
        });
        if (!created.ok) {
          throw new Error("Expected account creation to succeed.");
        }
        const accountId = created.account.id;

        const first = await storage.leases.acquireLease({
          accountId,
          worldId: 1,
          worldInstanceId: "w1-inst",
          nowMs: 10_000,
          ttlMs: 15_000,
        });
        expect(first.ok).toBe(true);
        if (!first.ok) {
          throw new Error("Expected first lease acquisition.");
        }
        expect(first.lease.leaseEpoch).toBe(1);

        const concurrent = await storage.leases.acquireLease({
          accountId,
          worldId: 2,
          worldInstanceId: "w2-inst",
          nowMs: 12_000,
          ttlMs: 15_000,
        });
        expect(concurrent.ok).toBe(false);
        if (concurrent.ok) {
          throw new Error("Expected concurrent login rejection.");
        }
        expect(concurrent.reason).toBe("ALREADY_ACTIVE");

        const movedSnapshot = { ...createDefaultPlayerSnapshot(), x: 3250, z: 3260 };
        const cp1 = await storage.saves.checkpointFenced({
          accountId,
          worldId: 1,
          worldInstanceId: "w1-inst",
          leaseEpoch: 1,
          saveSeq: 1,
          reason: "checkpoint",
          snapshot: movedSnapshot,
          nowMs: 13_000,
        });
        expect(cp1).toEqual({ ok: true, saveSeq: 1 });

        const evictedCount = await storage.leases.evictWorldLeases(1, "w1-inst", 26_000, 10_000);
        expect(evictedCount).toBe(0);

        const renewedRevoked = await storage.leases.renewWorldLeases(
          1,
          "w1-inst",
          [{ accountId, leaseEpoch: 1 }],
          40_000,
        );
        expect(renewedRevoked).toEqual([]);

        const evictedLive = await storage.leases.evictWorldLeases(1, "w1-inst", 30_000, 10_000);
        expect(evictedLive).toBe(1);

        const hopBlocked = await storage.leases.acquireLease({
          accountId,
          worldId: 2,
          worldInstanceId: "w2-inst",
          nowMs: 35_000,
          ttlMs: 15_000,
        });
        expect(hopBlocked).toEqual({ ok: false, reason: "HOP_BLOCKED", remainingMs: 5_000 });

        const failover = await storage.leases.acquireLease({
          accountId,
          worldId: 2,
          worldInstanceId: "w2-inst",
          nowMs: 41_000,
          ttlMs: 15_000,
        });
        expect(failover.ok).toBe(true);
        if (!failover.ok) {
          throw new Error("Expected failover acquisition.");
        }
        expect(failover.lease.leaseEpoch).toBe(2);

        const staleCheckpoint = await storage.saves.checkpointFenced({
          accountId,
          worldId: 1,
          worldInstanceId: "w1-inst",
          leaseEpoch: 1,
          saveSeq: 2,
          reason: "checkpoint",
          snapshot: { ...movedSnapshot, x: 3000 },
          nowMs: 42_000,
        });
        expect(staleCheckpoint).toEqual({ ok: false, reason: "STALE_LEASE" });

        const staleRelease = await storage.leases.releaseLeaseWithSave({
          accountId,
          worldId: 1,
          worldInstanceId: "w1-inst",
          leaseEpoch: 1,
          saveSeq: 3,
          reason: "logout",
          snapshot: { ...movedSnapshot, x: 2900 },
          nowMs: 43_000,
        });
        expect(staleRelease).toBe(false);

        const validRelease = await storage.leases.releaseLeaseWithSave({
          accountId,
          worldId: 2,
          worldInstanceId: "w2-inst",
          leaseEpoch: 2,
          saveSeq: 2,
          reason: "logout",
          snapshot: { ...movedSnapshot, x: 3300, z: 3310 },
          nowMs: 44_000,
        });
        expect(validRelease).toBe(true);

        const finalSave = await storage.saves.loadByAccountId(accountId);
        expect(finalSave?.snapshot.x).toBe(3300);
        expect(finalSave?.snapshot.z).toBe(3310);
        expect(finalSave?.leaseEpoch).toBe(2);

        const history = await storage.saves.listHistory(accountId, 10);
        expect(history).toHaveLength(2);
        expect(history[0]?.reason).toBe("logout");
        expect(history[1]?.reason).toBe("checkpoint");
      } finally {
        await cleanup();
      }
    });
  });
}

describe("Storage security primitives", () => {
  it("generates monotonic RFC 9562 UUIDv7 identifiers and hashes passwords via scrypt", async () => {
    const id1 = generateUuidV7(1_700_000_000_000);
    const id2 = generateUuidV7(1_700_000_001_000);
    expect(id1).toMatch(/^[0-9a-f]{8}-[0-9a-f]{4}-7[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}$/u);
    expect(id2 > id1).toBe(true);

    const hash = await hashPassword("correct-horse");
    expect(hash.startsWith("scrypt$")).toBe(true);
    expect(await verifyPassword("correct-horse", hash)).toBe(true);
    expect(await verifyPassword("wrong-horse", hash)).toBe(false);
    expect(await verifyPassword("anything", "invalid-format")).toBe(false);
  });
});

runStorageContractSuite("SQLite :memory:", () => {
  const storage = createSqliteStorage({ filename: ":memory:" });
  return Promise.resolve({
    storage,
    cleanup: () => storage.close(),
  });
});

runStorageContractSuite("SQLite file WAL", () => {
  const tempDir = mkdtempSync(path.join(os.tmpdir(), "open592-sqlite-"));
  const filePath = path.join(tempDir, "open592.sqlite");
  const storage = createSqliteStorage({ filename: filePath });
  return Promise.resolve({
    storage,
    cleanup: async () => {
      await storage.close();
      rmSync(tempDir, { force: true, recursive: true });
    },
  });
});

const pgTestUrl = process.env["OPEN592_TEST_DATABASE_URL"];
if (pgTestUrl !== undefined && pgTestUrl.length > 0) {
  runStorageContractSuite("PostgreSQL", () => {
    const storage = createPostgresStorage({ connectionString: pgTestUrl });
    return Promise.resolve({
      storage,
      cleanup: () => storage.close(),
    });
  });
}
