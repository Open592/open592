import { createHash } from "node:crypto";
import fs from "node:fs";
import net from "node:net";
import os from "node:os";
import path from "node:path";
import { inflateRawSync } from "node:zlib";
import { afterEach, describe, expect, it } from "vitest";

import {
  ASSETS_BY_REMOTE_NAME,
  AssetServer,
  parseJavConfig,
  prepareAssetBuffer,
  prepareAssetFile,
  rewriteJavConfig,
} from "@open592/assets";
import type { GameAsset } from "@open592/assets";
import { CoordinatorRuntime } from "@open592/coordinator";
import { Logger, MemorySink } from "@open592/logging";
import { RsaDecryptor, SERVICE_SELECTOR, WORLD_FLAGS } from "@open592/protocol";
import { createSqliteStorage } from "@open592/storage";
import { TcpGameServer, WorldState } from "@open592/world";

const tempDirs: string[] = [];

function createTestLogger(): Logger {
  return new Logger("server-test", "test", "fatal", {}, [new MemorySink()]);
}

afterEach(() => {
  while (tempDirs.length > 0) {
    const dir = tempDirs.pop();
    if (dir !== undefined) {
      fs.rmSync(dir, { recursive: true, force: true });
    }
  }
});

describe("HTTP AssetServer, asset re-deflation, jav_config rewriting, and JAGGRAB", () => {
  it("re-deflates decompressed .lib assets to exact compressedSize and verifies SHA-1", () => {
    const payload = new Uint8Array(2048);
    for (let i = 0; i < payload.length; i += 1) {
      payload[i] = (i * 13) & 0x0f;
    }
    const sha1 = createHash("sha1").update(payload).digest("hex");
    const syntheticAsset: GameAsset = {
      localName: "synthetic.dll",
      remoteName: "synthetic_0.lib",
      uncompressedSize: payload.length,
      compressedSize: 600,
      sha1,
    };
    const manifest = new Map<string, GameAsset>([[syntheticAsset.remoteName, syntheticAsset]]);

    const prepared = prepareAssetBuffer(payload, syntheticAsset.remoteName, manifest);
    expect(prepared.mode).toBe("redeflated");
    expect(prepared.bytes.length).toBe(600);
    expect(new Uint8Array(inflateRawSync(prepared.bytes))).toEqual(payload);

    const badManifest = new Map<string, GameAsset>([
      [syntheticAsset.remoteName, { ...syntheticAsset, sha1: "0".repeat(40) }],
    ]);
    expect(() => prepareAssetBuffer(payload, syntheticAsset.remoteName, badManifest)).toThrow(
      /SHA-1 mismatch/u,
    );
  });

  it("strips suppress_sha and rewrites codebase/serverlist in jav_config.ws", () => {
    const sample = [
      "title=RuneScape",
      "serverlist=http://127.0.0.1:8000/jav_config_serverlist.ws",
      "codebase=http://127.0.0.1:8000/",
      "msg=lang2=Français",
      "param=suppress_sha=1",
      "param=sitesettings_member=1",
      "param=advert=1",
      "",
      "[serverid-1]",
      "title=ServerOne",
      "",
    ].join("\n");

    const rewritten = rewriteJavConfig(Buffer.from(sample, "latin1"), {
      codebase: "http://127.0.0.1:9123/",
      serverlist: "http://127.0.0.1:9123/jav_config_serverlist.ws",
      stripSuppressSha: true,
      params: { advert: "0" },
    });

    const text = Buffer.from(rewritten.bytes).toString("latin1");
    expect(text).not.toContain("suppress_sha");
    expect(text).toContain("msg=lang2=Français");
    expect(text).toContain("[serverid-1]");

    const parsed = parseJavConfig(text);
    expect(parsed.settings["codebase"]).toBe("http://127.0.0.1:9123/");
    expect(parsed.settings["serverlist"]).toBe("http://127.0.0.1:9123/jav_config_serverlist.ws");
    expect(parsed.params["suppress_sha"]).toBeUndefined();
    expect(parsed.params["advert"]).toBe("0");
  });

  it("serves rewritten jav_config.ws over HTTP and assets over JAGGRAB", async () => {
    const dir = fs.mkdtempSync(path.join(os.tmpdir(), "open592-http-"));
    tempDirs.push(dir);
    fs.writeFileSync(
      path.join(dir, "jav_config.ws"),
      "codebase=http://old:8000/\nserverlist=http://old:8000/jav_config_serverlist.ws\nparam=suppress_sha=1\nparam=advert=1\n",
      "latin1",
    );
    fs.writeFileSync(path.join(dir, "sample.bin"), new Uint8Array([1, 2, 3, 4, 5]));

    const httpServer = new AssetServer({
      clientFilesDir: dir,
      host: "127.0.0.1",
      port: 0,
      logger: createTestLogger(),
    });
    const coordinator = new CoordinatorRuntime({
      storage: createSqliteStorage({ filename: ":memory:" }),
      sweepIntervalMs: 0,
      logger: createTestLogger(),
    });
    await coordinator.start();
    const coordConn = coordinator.createInProcessClient();
    const tcpServer = new TcpGameServer({
      host: "127.0.0.1",
      port: 0,
      metadata: {
        worldId: 14,
        instanceId: "test-w14",
        publicHost: "127.0.0.1",
        location: { flagId: 77, name: "United States" },
        flags: WORLD_FLAGS.MEMBERS,
        activity: "Test",
        maxPlayers: 2000,
      },
      coordinator: coordConn.client,
      releaseSession: () => Promise.resolve(),
      clientFilesDir: dir,
      world: new WorldState({ xteaKeys: new Map() }),
      rsaDecryptor: new RsaDecryptor(),
      logger: createTestLogger(),
    });

    const httpPort = await httpServer.start();
    const tcpPort = await tcpServer.start();
    try {
      const res = await fetch(`http://127.0.0.1:${httpPort}/jav_config.ws`);
      expect(res.status).toBe(200);
      const body = await res.text();
      expect(body).toContain(`codebase=http://127.0.0.1:${httpPort}/`);
      expect(body).toContain(`serverlist=http://127.0.0.1:${httpPort}/jav_config_serverlist.ws`);
      expect(body).not.toContain("suppress_sha");
      expect(body).toContain("param=advert=0");

      const headRes = await fetch(`http://127.0.0.1:${httpPort}/sample.bin`, { method: "HEAD" });
      expect(headRes.status).toBe(200);
      expect(headRes.headers.get("content-length")).toBe("5");

      const missingRes = await fetch(`http://127.0.0.1:${httpPort}/missing.bin`);
      expect(missingRes.status).toBe(404);

      const jaggrabData = await new Promise<Uint8Array>((resolve, reject) => {
        const sock = net.createConnection({ host: "127.0.0.1", port: tcpPort });
        const chunks: Buffer[] = [];
        sock.on("data", (chunk: Buffer) => {
          chunks.push(chunk);
        });
        sock.on("end", () => {
          resolve(new Uint8Array(Buffer.concat(chunks)));
        });
        sock.on("error", reject);
        sock.write(
          Buffer.concat([
            Buffer.from([SERVICE_SELECTOR.JAGGRAB]),
            Buffer.from("JAGGRAB /sample.bin\n\n", "ascii"),
          ]),
        );
      });
      expect([...jaggrabData]).toEqual([1, 2, 3, 4, 5]);
    } finally {
      await tcpServer.stop();
      await coordConn.client.close();
      await coordinator.stop();
      await httpServer.stop();
    }
  });

  it("re-deflates real historical native .lib files in open592-nonfree when present", () => {
    const clientFilesDir = path.resolve(
      import.meta.dirname,
      "..",
      "..",
      "..",
      "open592-nonfree",
      "ClientFiles",
    );
    if (!fs.existsSync(clientFilesDir)) {
      return;
    }

    const targets = ["jaggl_0_-1130093070.lib", "jagmisc_0_114101007.lib", "sw3d_0_1391948385.lib"];
    for (const remoteName of targets) {
      const fullPath = path.join(clientFilesDir, remoteName);
      if (!fs.existsSync(fullPath)) {
        continue;
      }
      const asset = ASSETS_BY_REMOTE_NAME.get(remoteName);
      expect(asset).toBeDefined();
      const prepared = prepareAssetFile(fullPath, remoteName);
      expect(prepared.mode).toBe("redeflated");
      expect(prepared.bytes.length).toBe(asset?.compressedSize);
    }
  });
});
