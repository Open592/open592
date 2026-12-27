import { createHash } from "node:crypto";
import fs from "node:fs";
import os from "node:os";
import path from "node:path";
import { crc32 } from "node:zlib";

import { PacketBuffer } from "@open592/protocol";

import { MASTER_ARCHIVE_ID } from "../../src/cache/cacheStore.ts";
import { encodeGzipContainer, nameHash, wireContainer } from "../../src/cache/container.ts";
import { mapSquareKey } from "../../src/cache/mapData.ts";
import { MAP_ARCHIVE_ID } from "../../src/cache/mapPatches.ts";
import { encodeReferenceTable } from "../../src/cache/referenceTable.ts";
import type { ReferenceTable } from "../../src/cache/referenceTable.ts";

/** Synthetic on-disk cache fixture pairing an Archive 5 cache with a verified map-patches overlay. */
export interface SyntheticArchive5Fixture {
  /** Temporary root directory created for this fixture. */
  readonly rootDir: string;
  /** Original cache directory holding {@code main_file_cache.dat2} and {@code .idx*} files. */
  readonly originalDir: string;
  /** Sibling {@code map-patches/} directory with {@code manifest.json} and {@code l53_45.dat}. */
  readonly patchesDir: string;
  /** Archive 5 group id of {@code l53_45}. */
  readonly groupId: number;
  /** Raw bytes written to {@code l53_45.dat}. */
  readonly patchedBytes: Uint8Array;
  /** Signed 32-bit wire CRC-32 of {@code l53_45.dat}. */
  readonly patchedCrc: number;
}

function toSignedInt32(value: number): number {
  const unsigned = value >>> 0;
  return unsigned >= 0x8000_0000 ? unsigned - 0x1_0000_0000 : unsigned;
}

function writeDiskCache(
  dir: string,
  groups: readonly {
    readonly archive: number;
    readonly group: number;
    readonly data: Uint8Array;
  }[],
): void {
  const sectors: Uint8Array[] = [new Uint8Array(520)];
  const idxMap = new Map<
    number,
    Map<number, { readonly length: number; readonly sector: number }>
  >();
  for (const item of groups) {
    const startSector = sectors.length;
    let offset = 0;
    let chunk = 0;
    while (offset < item.data.length) {
      const sector = new Uint8Array(520);
      const view = new DataView(sector.buffer);
      const take = Math.min(512, item.data.length - offset);
      const next = offset + take < item.data.length ? sectors.length + 1 : 0;
      view.setUint16(0, item.group, false);
      view.setUint16(2, chunk, false);
      sector[4] = (next >>> 16) & 0xff;
      sector[5] = (next >>> 8) & 0xff;
      sector[6] = next & 0xff;
      sector[7] = item.archive & 0xff;
      sector.set(item.data.subarray(offset, offset + take), 8);
      sectors.push(sector);
      offset += take;
      chunk += 1;
    }
    const entries =
      idxMap.get(item.archive) ??
      new Map<number, { readonly length: number; readonly sector: number }>();
    entries.set(item.group, { length: item.data.length, sector: startSector });
    idxMap.set(item.archive, entries);
  }
  fs.writeFileSync(path.join(dir, "main_file_cache.dat2"), Buffer.concat(sectors));
  for (const [archive, entries] of idxMap) {
    const idx = new Uint8Array((Math.max(...entries.keys()) + 1) * 6);
    for (const [group, meta] of entries) {
      const off = group * 6;
      idx[off] = (meta.length >>> 16) & 0xff;
      idx[off + 1] = (meta.length >>> 8) & 0xff;
      idx[off + 2] = meta.length & 0xff;
      idx[off + 3] = (meta.sector >>> 16) & 0xff;
      idx[off + 4] = (meta.sector >>> 8) & 0xff;
      idx[off + 5] = meta.sector & 0xff;
    }
    fs.writeFileSync(path.join(dir, `main_file_cache.idx${archive}`), idx);
  }
}

/** Creates a temporary Archive 5 cache with a single verified {@code l53_45} map-patch overlay. */
export function createSyntheticArchive5Cache(): SyntheticArchive5Fixture {
  const rootDir = fs.mkdtempSync(path.join(os.tmpdir(), "open592-mappatches-"));
  const originalDir = path.join(rootDir, "original");
  const patchesDir = path.join(rootDir, "map-patches");
  fs.mkdirSync(originalDir, { recursive: true });
  fs.mkdirSync(patchesDir, { recursive: true });

  const groupId = 12;
  const origStored = encodeGzipContainer(Uint8Array.from([0xde, 0xad, 0xbe, 0xef]), 7);
  const origCrc = toSignedInt32(crc32(wireContainer(origStored)));

  const locBuf = new PacketBuffer()
    .pSmart1Or2(101)
    .pSmart1Or2(((0 << 12) | (5 << 6) | 9) + 1)
    .p1((10 << 2) | 2)
    .p1(0)
    .p1(0);
  const patchedBytes = encodeGzipContainer(locBuf.toUint8Array(), 8);
  const patchedCrc = toSignedInt32(crc32(wireContainer(patchedBytes)));
  const patchedSha = createHash("sha256").update(patchedBytes).digest("hex");

  const entry = {
    groupId,
    nameHash: nameHash("l53_45"),
    crc: origCrc,
    version: 7,
    fileIds: [0],
    fileNameHashes: [-1],
  };
  const baseTable: ReferenceTable = {
    protocol: 6,
    version: 887,
    flags: 1,
    groups: [entry],
    byId: new Map([[groupId, entry]]),
    byNameHash: new Map([[entry.nameHash, entry]]),
  };
  writeDiskCache(originalDir, [
    {
      archive: MASTER_ARCHIVE_ID,
      group: MAP_ARCHIVE_ID,
      data: encodeGzipContainer(encodeReferenceTable(baseTable)),
    },
    { archive: MAP_ARCHIVE_ID, group: groupId, data: origStored },
  ]);

  fs.writeFileSync(path.join(patchesDir, "l53_45.dat"), patchedBytes);
  fs.writeFileSync(
    path.join(patchesDir, "manifest.json"),
    JSON.stringify({
      schemaVersion: 1,
      patchedArchive5Version: 888,
      patches: [
        {
          name: "l53_45",
          mapX: 53,
          mapZ: 45,
          mapsquare: mapSquareKey(53, 45),
          groupId,
          file: "l53_45.dat",
          sha256: patchedSha,
          originalVersion: 7,
          patchedVersion: 8,
          originalCrc: origCrc,
          patchedCrc,
          kind: "donor_stitched",
          tier: "T1_near_identical",
        },
      ],
    }),
  );

  return { rootDir, originalDir, patchesDir, groupId, patchedBytes, patchedCrc };
}
