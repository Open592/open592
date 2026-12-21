import { createHash } from "node:crypto";
import fs from "node:fs";
import { constants, deflateRawSync, inflateRawSync } from "node:zlib";

import { deflateRawHighRatio } from "./rawDeflate.ts";

/** Metadata for a revision-592 loader asset matching {@code GameAssets.java}. */
export interface GameAsset {
  /** Filename saved inside the client cache directory. */
  readonly localName: string;
  /** Filename requested over HTTP or JAGGRAB from the codebase server. */
  readonly remoteName: string;
  /** Exact uncompressed byte length expected after optional inflation. */
  readonly uncompressedSize: number;
  /** Exact wire byte length the loader reads from the HTTP/JAGGRAB stream. */
  readonly compressedSize: number;
  /** Lowercase hex SHA-1 digest of the uncompressed asset bytes. */
  readonly sha1: string;
}

/** Prepared wire bytes and preparation strategy for an HTTP or JAGGRAB asset response. */
export interface PreparedAsset {
  /** Exact bytes to send on the wire. */
  readonly bytes: Uint8Array;
  /** Diagnostic label describing how the bytes were prepared. */
  readonly mode: "raw_unlisted" | "raw_wire" | "redeflated" | "raw_size_mismatch";
}

/** Complete revision-592 loader asset manifest (gamepack, unpacker, and platform natives). */
export const ALL_GAME_ASSETS: readonly GameAsset[] = [
  {
    localName: "game_unpacker.dat",
    remoteName: "unpackclass_-1911426584.pack",
    uncompressedSize: 19788,
    compressedSize: 19788,
    sha1: "fd98bd647e9ad299f82e548d12ee29ee01768759",
  },
  {
    localName: "main_file_cache.dat3",
    remoteName: "runescape_314604542.pack200",
    uncompressedSize: 639675,
    compressedSize: 639675,
    sha1: "ec95e23db0322a6e8741ba3a5ff3a25744f1a20e",
  },
  {
    localName: "main_file_cache.dat4",
    remoteName: "runescape_-682932437.js5",
    uncompressedSize: 636829,
    compressedSize: 636829,
    sha1: "07ad533cd18eb9bd9f5a3ac43573ceee1227bbd7",
  },
  {
    localName: "jaggl.dll",
    remoteName: "jaggl_0_-1130093070.lib",
    uncompressedSize: 94208,
    compressedSize: 39426,
    sha1: "83206de67f09cba8ad9fe4fe746df7dca84ba504",
  },
  {
    localName: "jaggl.dll",
    remoteName: "jaggl_1_1179221294.lib",
    uncompressedSize: 110080,
    compressedSize: 48059,
    sha1: "fc13e94a9ea0b1e5f6444b790d8855fe6873bdc2",
  },
  {
    localName: "libjaggl.so",
    remoteName: "jaggl_2_-548835062.lib",
    uncompressedSize: 87376,
    compressedSize: 25981,
    sha1: "93836bb56b47536c17c935959bce0c3de2f86091",
  },
  {
    localName: "libjaggl.so",
    remoteName: "jaggl_3_-581691436.lib",
    uncompressedSize: 97581,
    compressedSize: 28423,
    sha1: "22aea028d0efd4d45126ca0e4255ed3853f5002f",
  },
  {
    localName: "libjaggl.jnilib",
    remoteName: "jaggl_4_1029766189.lib",
    uncompressedSize: 59376,
    compressedSize: 14328,
    sha1: "4db6bfd9733880621563e4251cf72cb4c715f1f7",
  },
  {
    localName: "libjaggl.jnilib",
    remoteName: "jaggl_5_1252069219.lib",
    uncompressedSize: 71212,
    compressedSize: 19999,
    sha1: "bf5d622f01c07ce0f747abd6898056da4500c18a",
  },
  {
    localName: "libjaggl.jnilib",
    remoteName: "jaggl_6_870681949.lib",
    uncompressedSize: 71088,
    compressedSize: 18957,
    sha1: "c8b5d8ae4747fd16c3175865c078b81902cee210",
  },
  {
    localName: "libjaggl.jnilib",
    remoteName: "jaggl_7_790684012.lib",
    uncompressedSize: 210352,
    compressedSize: 53034,
    sha1: "597276441a1786f09c5dded3829f8c85a481b1a3",
  },
  {
    localName: "jagmisc.dll",
    remoteName: "jagmisc_0_114101007.lib",
    uncompressedSize: 49152,
    compressedSize: 24517,
    sha1: "88baf5e917bb6a7e7c5e6fbe20d9c69b80b10468",
  },
  {
    localName: "jagmiscms.dll",
    remoteName: "jagmisc_1_444701676.lib",
    uncompressedSize: 49152,
    compressedSize: 24946,
    sha1: "8b7cff0d2acfd59445a1ab3f9e744e670ef",
  },
  {
    localName: "jagmisc64.dll",
    remoteName: "jagmisc_2_694048027.lib",
    uncompressedSize: 58880,
    compressedSize: 29494,
    sha1: "41b7481108f29283749a561daa33edc0073ccf59",
  },
  {
    localName: "sw3d.dll",
    remoteName: "sw3d_0_1391948385.lib",
    uncompressedSize: 824832,
    compressedSize: 255346,
    sha1: "faf0250b52487a31945d9e09e72e4a3b052a3482",
  },
];

/** Manifest lookup indexed by {@link GameAsset.remoteName}. */
export const ASSETS_BY_REMOTE_NAME: ReadonlyMap<string, GameAsset> = new Map<string, GameAsset>(
  ALL_GAME_ASSETS.map((asset) => [asset.remoteName, asset]),
);

/** Transforms raw on-disk asset bytes into exact revision-592 loader wire bytes with SHA-1 verification. */
export function prepareAssetBuffer(
  data: Uint8Array,
  remoteName: string,
  manifest: ReadonlyMap<string, GameAsset> = ASSETS_BY_REMOTE_NAME,
): PreparedAsset {
  const asset = manifest.get(remoteName);
  if (asset === undefined) {
    return { bytes: data, mode: "raw_unlisted" };
  }
  if (data.length === asset.compressedSize) {
    return { bytes: data, mode: "raw_wire" };
  }
  const isDeflated = asset.compressedSize !== asset.uncompressedSize;
  if (data.length === asset.uncompressedSize && isDeflated) {
    let deflated: Uint8Array = deflateRawSync(data, { level: constants.Z_BEST_COMPRESSION });
    if (deflated.length > asset.compressedSize) {
      deflated = deflateRawHighRatio(data);
    }
    if (deflated.length > asset.compressedSize) {
      throw new Error(
        `${remoteName}: re-deflated stream (${deflated.length}B) exceeds loader compressedSize (${asset.compressedSize}B)`,
      );
    }
    const padded = new Uint8Array(asset.compressedSize);
    padded.set(deflated, 0);

    const inflated = inflateRawSync(padded);
    if (inflated.length !== asset.uncompressedSize) {
      throw new Error(
        `${remoteName}: round-trip inflate length mismatch (${inflated.length}B != ${asset.uncompressedSize}B)`,
      );
    }
    const digest = createHash("sha1").update(inflated).digest("hex");
    if (digest !== asset.sha1) {
      throw new Error(`${remoteName}: round-trip SHA-1 mismatch (${digest} != ${asset.sha1})`);
    }
    return { bytes: padded, mode: "redeflated" };
  }
  return { bytes: data, mode: "raw_size_mismatch" };
}

/** Reads an asset file from disk and prepares its wire bytes via {@link prepareAssetBuffer}. */
export function prepareAssetFile(
  filePath: string,
  remoteName: string,
  manifest: ReadonlyMap<string, GameAsset> = ASSETS_BY_REMOTE_NAME,
): PreparedAsset {
  const raw = fs.readFileSync(filePath);
  const view = new Uint8Array(raw.buffer, raw.byteOffset, raw.byteLength);
  return prepareAssetBuffer(view, remoteName, manifest);
}
