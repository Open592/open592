import { describe, expect, it } from "vitest";

import {
  LOGIN_STATUS,
  PacketBuffer,
  PLAYER_SNAPSHOT_SCHEMA_VERSION,
  WORLD_FLAGS,
  computeCombatLevel,
  computeTotalLevel,
  createDefaultPlayerSnapshot,
  deserializePlayerSnapshot,
  encodeWorldListResponse,
  formatDisplayName,
  normalizeUsername,
  serializePlayerSnapshot,
} from "../src/index.ts";
import type { WorldDirectorySnapshot } from "../src/index.ts";

describe("PlayerSnapshot", () => {
  it("round-trips the default Lumbridge snapshot through JSON serialization", () => {
    const original = createDefaultPlayerSnapshot();
    const json = serializePlayerSnapshot(original);
    const decoded = deserializePlayerSnapshot(json);

    expect(decoded.schemaVersion).toBe(PLAYER_SNAPSHOT_SCHEMA_VERSION);
    expect(decoded).toEqual(original);
    expect(computeTotalLevel(decoded.skills)).toBe(33);
    expect(computeCombatLevel(decoded.skills)).toBe(3);
  });

  it("rejects malformed JSON payloads", () => {
    expect(() => deserializePlayerSnapshot("{}")).toThrow("Invalid PlayerSnapshot");
  });
});

describe("Username normalization and formatting", () => {
  it("normalizes Base37 names and formats display names", () => {
    expect(normalizeUsername("  Zezima 123  ")).toBe("zezima_123");
    expect(formatDisplayName("zezima_123")).toBe("Zezima 123");
    expect(formatDisplayName("")).toBe("Player");
  });
});

describe("World list wire encoding", () => {
  const directory: WorldDirectorySnapshot = {
    checksum: 7,
    worlds: [
      {
        metadata: {
          worldId: 1,
          instanceId: "inst-1",
          publicHost: "world1.example.com",
          location: { flagId: 77, name: "United States" },
          flags: WORLD_FLAGS.MEMBERS,
          activity: "Trade",
          maxPlayers: 2000,
        },
        state: "ONLINE",
        playerCount: 42,
      },
      {
        metadata: {
          worldId: 2,
          instanceId: "inst-2",
          publicHost: "world2.example.com",
          location: { flagId: 77, name: "United States" },
          flags: WORLD_FLAGS.NONE,
          activity: "Free",
          maxPlayers: 2000,
        },
        state: "OFFLINE",
        playerCount: -1,
      },
    ],
  };

  it("includes full world metadata when checksum differs and marks offline worlds as 65535", () => {
    const wire = encodeWorldListResponse(directory, 0);
    const buf = new PacketBuffer(wire);
    expect(buf.g1()).toBe(LOGIN_STATUS.CONTINUE);
    const bodyLen = buf.g2();
    expect(bodyLen).toBe(wire.length - 3);
    expect(buf.g1()).toBe(1);
    expect(buf.g1()).toBe(1);
    expect(buf.gSmart1Or2()).toBe(1);
    expect(buf.gSmart1Or2()).toBe(77);
    expect(buf.gjstr2()).toBe("United States");
    expect(buf.gSmart1Or2()).toBe(1);
    expect(buf.gSmart1Or2()).toBe(2);
    expect(buf.gSmart1Or2()).toBe(2);

    expect(buf.gSmart1Or2()).toBe(0);
    expect(buf.g1()).toBe(0);
    expect(buf.g4()).toBe(WORLD_FLAGS.MEMBERS);
    expect(buf.gjstr2()).toBe("Trade");
    expect(buf.gjstr2()).toBe("world1.example.com");

    expect(buf.gSmart1Or2()).toBe(1);
    expect(buf.g1()).toBe(0);
    expect(buf.g4()).toBe(WORLD_FLAGS.NONE);
    expect(buf.gjstr2()).toBe("Free");
    expect(buf.gjstr2()).toBe("world2.example.com");

    expect(buf.g4()).toBe(7);

    expect(buf.gSmart1Or2()).toBe(0);
    expect(buf.g2()).toBe(42);
    expect(buf.gSmart1Or2()).toBe(1);
    expect(buf.g2()).toBe(0xffff);
    expect(buf.remaining).toBe(0);
  });

  it("sends incremental player counts only when client checksum matches", () => {
    const wire = encodeWorldListResponse(directory, 7);
    const buf = new PacketBuffer(wire);
    expect(buf.g1()).toBe(0);
    buf.g2();
    expect(buf.g1()).toBe(1);
    expect(buf.g1()).toBe(0);
    expect(buf.gSmart1Or2()).toBe(0);
    expect(buf.g2()).toBe(42);
    expect(buf.gSmart1Or2()).toBe(1);
    expect(buf.g2()).toBe(0xffff);
    expect(buf.remaining).toBe(0);
  });
});
