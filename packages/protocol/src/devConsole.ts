import { PacketBuffer } from "./packetBuffer.ts";

/** Decoded inbound {@code ClientProt.CLIENT_CHEAT} (opcode 78) payload. */
export interface ClientCheatPacket {
  /** True when triggered by a JMod modifier shortcut (Ctrl+Shift+Click, World Map Ctrl+Click, Ctrl+Shift+Wheel). */
  readonly fromShortcut: boolean;
  /** Original untrimmed command text received from the client. */
  readonly raw: string;
  /** Lowercased primary command token, or empty string when blank. */
  readonly command: string;
  /** Whitespace-delimited arguments following {@link command}. */
  readonly args: readonly string[];
}

/** Parsed coordinate target returned by {@link parseTeleportTarget}. */
export interface ParsedTeleportTarget {
  /** Absolute X coordinate ({@code 0..16383}). */
  readonly x: number;
  /** Absolute Z coordinate ({@code 0..16383}). */
  readonly z: number;
  /** Plane index ({@code 0..3}), or {@code undefined} to preserve the caller's current plane. */
  readonly plane: number | undefined;
  /** Number of argument tokens consumed from the input array. */
  readonly consumedArgs: number;
}

/** Client {@code startsWith} prefixes intercepted by {@code ClientConsole.executeCommand} before {@code CLIENT_CHEAT}. */
export const CLIENT_PREFIX_TRAPS: readonly string[] = [
  "shadows",
  "textures",
  "setba",
  "setparticles",
  "rect_debug",
  "bloom",
  "mc",
  "cachespace",
  "pc",
  "cpuusage",
  "getclientvarpbit",
  "getclientvarp",
  "csprofileclear",
  "csprofileoutputc",
  "csprofileoutputt",
  "texsize",
];

/** Returns the conflicting client {@code startsWith} trap prefix if {@code name} would be intercepted client-side. */
export function findClientPrefixTrap(name: string): string | undefined {
  const lower = name.trim().toLowerCase();
  return CLIENT_PREFIX_TRAPS.find((prefix) => lower.startsWith(prefix));
}

/** Decodes a {@code ClientProt.CLIENT_CHEAT} (opcode 78) packet body into command and argument tokens. */
export function decodeClientCheat(body: Uint8Array): ClientCheatPacket {
  const buf = new PacketBuffer(body);
  const fromShortcut = buf.g1() === 1;
  const raw = buf.gjstr();
  const trimmed = raw.trim();
  if (trimmed.length === 0) {
    return { fromShortcut, raw, command: "", args: [] };
  }
  const tokens = trimmed.split(/\s+/u);
  const command = (tokens[0] ?? "").toLowerCase();
  return { fromShortcut, raw, command, args: tokens.slice(1) };
}

function parseStrictInt(raw: string | undefined): number | undefined {
  if (raw === undefined || !/^-?\d+$/u.test(raw)) {
    return undefined;
  }
  const value = Number(raw);
  return Number.isSafeInteger(value) ? value : undefined;
}

function inWorldRange(x: number, z: number, plane?: number): boolean {
  const planeOk = plane === undefined || (plane >= 0 && plane <= 3);
  return planeOk && x >= 0 && x <= 16_383 && z >= 0 && z <= 16_383;
}

/** Parses Jagex 5-part {@code plane,mx,mz,lx,lz} or space-separated {@code x z [plane]} teleport arguments. */
export function parseTeleportTarget(args: readonly string[]): ParsedTeleportTarget | undefined {
  const first = args[0];
  if (first === undefined) {
    return undefined;
  }
  if (first.includes(",")) {
    const parts = first.split(",");
    if (parts.length !== 5) {
      return undefined;
    }
    const plane = parseStrictInt(parts[0]);
    const mapX = parseStrictInt(parts[1]);
    const mapZ = parseStrictInt(parts[2]);
    const localX = parseStrictInt(parts[3]);
    const localZ = parseStrictInt(parts[4]);
    if (
      plane === undefined ||
      mapX === undefined ||
      mapZ === undefined ||
      localX === undefined ||
      localZ === undefined
    ) {
      return undefined;
    }
    if (localX < 0 || localX > 63 || localZ < 0 || localZ > 63) {
      return undefined;
    }
    const x = (mapX << 6) | localX;
    const z = (mapZ << 6) | localZ;
    return inWorldRange(x, z, plane) ? { x, z, plane, consumedArgs: 1 } : undefined;
  }

  const x = parseStrictInt(args[0]);
  const z = parseStrictInt(args[1]);
  if (x === undefined || z === undefined) {
    return undefined;
  }
  const maybePlane = parseStrictInt(args[2]);
  if (maybePlane !== undefined) {
    return inWorldRange(x, z, maybePlane)
      ? { x, z, plane: maybePlane, consumedArgs: 3 }
      : undefined;
  }
  return inWorldRange(x, z) ? { x, z, plane: undefined, consumedArgs: 2 } : undefined;
}
