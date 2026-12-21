import { PacketBuffer } from "../engine/packetBuffer.ts";
import { nameHash } from "./container.ts";

const FLAG_NAMES = 0x01;
const FLAG_WHIRLPOOL = 0x02;
const FLAG_SIZES = 0x04;
const FLAG_UNCOMPRESSED_CRC = 0x08;

/** Metadata for a single archive group decoded from a JS5 reference table. */
export interface GroupEntry {
  /** Archive group identifier. */
  readonly groupId: number;
  /** Optional signed 32-bit name hash when {@code FLAG_NAMES} is set. */
  readonly nameHash: number | undefined;
  /** Signed 32-bit CRC-32 of the group container. */
  readonly crc: number;
  /** Group revision number. */
  readonly version: number;
  /** Ordered member file identifiers within this group. */
  readonly fileIds: readonly number[];
}

/** Parsed JS5 archive reference table stored in archive 255. */
export interface ReferenceTable {
  /** Reference table protocol format version (5, 6, or 7). */
  readonly protocol: number;
  /** Archive revision number (0 for protocol 5). */
  readonly version: number;
  /** Feature flag bitmask. */
  readonly flags: number;
  /** Ordered catalogue of groups present in this archive. */
  readonly groups: readonly GroupEntry[];
  /** Lookup map from {@link GroupEntry.groupId} to its entry. */
  readonly byId: ReadonlyMap<number, GroupEntry>;
  /** Lookup map from {@link GroupEntry.nameHash} to its entry. */
  readonly byNameHash: ReadonlyMap<number, GroupEntry>;
}

function readBigSmart(buf: PacketBuffer): number {
  const peek = buf.g1();
  buf.position -= 1;
  if (peek < 0x80) {
    return buf.g2() & 0x7fff;
  }
  return buf.g4() & 0x7fff_ffff;
}

/** Parses a decompressed JS5 reference table payload (protocols 5, 6, and 7). */
export function parseReferenceTable(data: Uint8Array): ReferenceTable {
  const buf = new PacketBuffer(data);
  const protocol = buf.g1();
  if (protocol < 5 || protocol > 7) {
    throw new Error(`Unsupported JS5 reference table protocol: ${protocol}`);
  }

  const version = protocol >= 6 ? buf.g4s() : 0;
  const flags = buf.g1();
  const readCount = (): number => (protocol >= 7 ? readBigSmart(buf) : buf.g2());
  const groupCount = readCount();

  const groupIds: number[] = [];
  let acc = 0;
  for (let i = 0; i < groupCount; i += 1) {
    acc += readCount();
    groupIds.push(acc);
  }

  const nameHashes: Array<number | undefined> = [];
  if ((flags & FLAG_NAMES) === 0) {
    for (let i = 0; i < groupCount; i += 1) {
      nameHashes.push(undefined);
    }
  } else {
    for (let i = 0; i < groupCount; i += 1) {
      nameHashes.push(buf.g4s());
    }
  }

  const crcs: number[] = [];
  for (let i = 0; i < groupCount; i += 1) {
    crcs.push(buf.g4s());
  }

  if ((flags & FLAG_UNCOMPRESSED_CRC) !== 0) {
    buf.skip(groupCount * 4);
  }
  if ((flags & FLAG_WHIRLPOOL) !== 0) {
    buf.skip(groupCount * 64);
  }
  if ((flags & FLAG_SIZES) !== 0) {
    buf.skip(groupCount * 8);
  }

  const versions: number[] = [];
  for (let i = 0; i < groupCount; i += 1) {
    versions.push(buf.g4s());
  }

  const fileCounts: number[] = [];
  for (let i = 0; i < groupCount; i += 1) {
    fileCounts.push(readCount());
  }

  const fileIdsPerGroup: number[][] = [];
  for (let i = 0; i < groupCount; i += 1) {
    const count = fileCounts[i] ?? 0;
    const ids: number[] = [];
    let fileAcc = 0;
    for (let j = 0; j < count; j += 1) {
      fileAcc += readCount();
      ids.push(fileAcc);
    }
    fileIdsPerGroup.push(ids);
  }

  const groups: GroupEntry[] = [];
  const byId = new Map<number, GroupEntry>();
  const byNameHash = new Map<number, GroupEntry>();

  for (let i = 0; i < groupCount; i += 1) {
    const entry: GroupEntry = {
      groupId: groupIds[i] ?? 0,
      nameHash: nameHashes[i],
      crc: crcs[i] ?? 0,
      version: versions[i] ?? 0,
      fileIds: fileIdsPerGroup[i] ?? [],
    };
    groups.push(entry);
    byId.set(entry.groupId, entry);
    if (entry.nameHash !== undefined) {
      byNameHash.set(entry.nameHash, entry);
    }
  }

  return { protocol, version, flags, groups, byId, byNameHash };
}

/** Resolves a group entry from a {@link ReferenceTable} by its archive group name. */
export function findGroupByName(table: ReferenceTable, name: string): GroupEntry | undefined {
  return table.byNameHash.get(nameHash(name));
}
