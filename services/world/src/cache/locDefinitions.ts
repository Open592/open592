import { PacketBuffer } from "@open592/protocol";

import type { CacheStore } from "./cacheStore.ts";
import { decompressContainer, unpackGroupFiles } from "./container.ts";

const LOC_ARCHIVE_ID = 16;

/** Clipping and display fields extracted from a revision-592 Archive 16 loc definition. */
export interface LocClipDefinition {
  /** Tile width on the X axis before odd-rotation swap. */
  readonly width: number;
  /** Tile length on the Z axis before odd-rotation swap. */
  readonly length: number;
  /** Clipping behavior (0 none, 1 floor decoration, 2 solid). */
  readonly clipType: number;
  /** Whether this loc blocks projectiles/line of sight. */
  readonly blockProjectile: boolean;
  /** Whether this loc writes Tier 3 route-blocker flags (cleared by Archive 16 opcode 74, {@code breakroutefinding}). */
  readonly blockRoute: boolean;
  /** Display name (empty string when unnamed or {@code "null"}). */
  readonly name: string;
  /** Non-empty interaction option labels. */
  readonly actions: readonly string[];
}

/** Fallback definition matching {@code Class202} field initializers (1x1 solid). */
export const DEFAULT_LOC_CLIP: LocClipDefinition = {
  width: 1,
  length: 1,
  clipType: 2,
  blockProjectile: true,
  blockRoute: true,
  name: "",
  actions: [],
};

function skipModelBlock(buf: PacketBuffer): void {
  const count = buf.g1();
  for (let i = 0; i < count; i += 1) {
    buf.skip(1);
    const modelCount = buf.g1();
    buf.skip(modelCount * 2);
  }
}

function skipSimpleOpcode(op: number, buf: PacketBuffer): boolean {
  if (
    op === 21 ||
    op === 22 ||
    op === 23 ||
    op === 62 ||
    op === 64 ||
    op === 73 ||
    op === 82 ||
    op === 88 ||
    op === 89 ||
    op === 90 ||
    op === 91 ||
    op === 94 ||
    op === 95 ||
    op === 96 ||
    op === 97 ||
    op === 98 ||
    op === 103 ||
    op === 105
  ) {
    return true;
  }
  if (
    op === 19 ||
    op === 28 ||
    op === 29 ||
    op === 39 ||
    op === 69 ||
    op === 75 ||
    op === 81 ||
    op === 101 ||
    op === 104
  ) {
    buf.skip(1);
    return true;
  }
  if (
    op === 24 ||
    op === 60 ||
    op === 65 ||
    op === 66 ||
    op === 67 ||
    op === 68 ||
    op === 70 ||
    op === 71 ||
    op === 72 ||
    op === 93 ||
    op === 102 ||
    op === 107
  ) {
    buf.skip(2);
    return true;
  }
  if (op === 78 || op === 99 || op === 100) {
    buf.skip(3);
    return true;
  }
  if (op === 162 || op === 163) {
    buf.skip(4);
    return true;
  }
  return false;
}

function skipComplexOpcode(op: number, buf: PacketBuffer): boolean {
  if (op === 1) {
    skipModelBlock(buf);
    return true;
  }
  if (op === 5) {
    skipModelBlock(buf);
    skipModelBlock(buf);
    return true;
  }
  if (op === 40 || op === 41) {
    buf.skip(buf.g1() * 4);
    return true;
  }
  if (op === 42) {
    buf.skip(buf.g1());
    return true;
  }
  if (op === 79) {
    buf.skip(5);
    buf.skip(buf.g1() * 2);
    return true;
  }
  if (op === 77 || op === 92) {
    buf.skip(op === 92 ? 6 : 4);
    const count = buf.g1();
    buf.skip((count + 1) * 2);
    return true;
  }
  if (op === 106) {
    buf.skip(buf.g1() * 3);
    return true;
  }
  if (op === 160) {
    buf.skip(buf.g1() * 2);
    return true;
  }
  if (op === 249) {
    const count = buf.g1();
    for (let i = 0; i < count; i += 1) {
      const isString = buf.g1() === 1;
      buf.skip(3);
      if (isString) {
        buf.gjstr();
      } else {
        buf.skip(4);
      }
    }
    return true;
  }
  return false;
}

/** Decodes a single Archive 16 loc definition buffer into its clipping metadata. */
export function decodeLocDefinition(data: Uint8Array): LocClipDefinition {
  const buf = new PacketBuffer(data);
  let width = 1;
  let length = 1;
  let clipType = 2;
  let blockProjectile = true;
  let blockRoute = true;
  let name = "";
  const actions: string[] = [];

  while (buf.remaining > 0) {
    const op = buf.g1();
    if (op === 0) {
      break;
    }
    if (op === 2) {
      const rawName = buf.gjstr();
      name = rawName === "null" ? "" : rawName;
    } else if (op === 14) {
      width = buf.g1();
    } else if (op === 15) {
      length = buf.g1();
    } else if (op === 17) {
      clipType = 0;
      blockProjectile = false;
    } else if (op === 18) {
      blockProjectile = false;
    } else if (op === 27) {
      clipType = 1;
    } else if (op === 74) {
      blockRoute = false;
    } else if ((op >= 30 && op < 35) || (op >= 150 && op < 155)) {
      actions.push(buf.gjstr());
    } else if (!skipSimpleOpcode(op, buf) && !skipComplexOpcode(op, buf)) {
      throw new Error(`Unknown Archive 16 loc opcode ${op}`);
    }
  }

  return { width, length, clipType, blockProjectile, blockRoute, name, actions };
}

/** Lazily decodes and caches Archive 16 loc clipping definitions one group at a time. */
export class LocDefinitionStore {
  readonly #store: CacheStore;
  readonly #groups = new Map<number, ReadonlyMap<number, LocClipDefinition>>();

  /** Creates a lazy loc definition cache backed by {@code store}. */
  constructor(store: CacheStore) {
    this.#store = store;
  }

  /** Returns the clipping definition for {@code locId}, falling back to {@link DEFAULT_LOC_CLIP}. */
  get(locId: number): LocClipDefinition {
    const groupId = locId >>> 8;
    const fileId = locId & 0xff;
    let group = this.#groups.get(groupId);
    if (group === undefined) {
      group = this.#loadGroup(groupId);
      this.#groups.set(groupId, group);
    }
    return group.get(fileId) ?? DEFAULT_LOC_CLIP;
  }

  #loadGroup(groupId: number): ReadonlyMap<number, LocClipDefinition> {
    const out = new Map<number, LocClipDefinition>();
    const table = this.#store.getReferenceTable(LOC_ARCHIVE_ID);
    const entry = table?.byId.get(groupId);
    if (entry === undefined) {
      return out;
    }
    const raw = this.#store.readRawGroup(LOC_ARCHIVE_ID, groupId);
    if (raw === undefined) {
      return out;
    }
    const decoded = decompressContainer(raw);
    const files = unpackGroupFiles(decoded.payload, entry.fileIds.length);
    for (let i = 0; i < entry.fileIds.length; i += 1) {
      const fileId = entry.fileIds[i];
      const fileBytes = files[i];
      if (fileId === undefined || fileBytes === undefined) {
        continue;
      }
      try {
        out.set(fileId, decodeLocDefinition(fileBytes));
      } catch {
        continue;
      }
    }
    return out;
  }
}
