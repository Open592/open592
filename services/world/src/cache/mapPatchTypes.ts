import type { ReferenceTable } from "./referenceTable.ts";

/** Classification of an audited Archive 5 map-square patch. */
export type MapPatchKind = "proven_empty" | "donor_stitched";

/** Fidelity tier assigned to an audited Archive 5 map-square patch. */
export type MapPatchTier =
  | "exact_empty"
  | "T1_near_identical"
  | "T2_high_fidelity"
  | "T3_filtered_post592"
  | "T4_approx";

/** Single verified map-square entry declared in {@code map-patches/manifest.json}. */
export interface MapPatchEntry {
  /** Archive 5 group name ({@code l<mapX>_<mapZ>}). */
  readonly name: string;
  /** Map-square X coordinate ({@code worldX >> 6}). */
  readonly mapX: number;
  /** Map-square Z coordinate ({@code worldZ >> 6}). */
  readonly mapZ: number;
  /** Packed 16-bit region id ({@code (mapX << 8) | mapZ}). */
  readonly mapsquare: number;
  /** Archive 5 group id replaced by this overlay entry. */
  readonly groupId: number;
  /** Relative container filename inside the {@code map-patches} directory. */
  readonly file: string;
  /** Lowercase hex SHA-256 digest of the on-disk {@code .dat} container file. */
  readonly sha256: string;
  /** Original Archive 5 group version prior to patching. */
  readonly originalVersion: number;
  /** Incremented Archive 5 group version advertised by the patched reference table. */
  readonly patchedVersion: number;
  /** Original signed 32-bit wire CRC-32 prior to patching. */
  readonly originalCrc: number;
  /** Signed 32-bit wire CRC-32 of the unencrypted patched container. */
  readonly patchedCrc: number;
  /** Provenance category ({@code proven_empty} or {@code donor_stitched}). */
  readonly kind: MapPatchKind;
  /** Audited fidelity tier. */
  readonly tier: MapPatchTier;
}

/** Parsed {@code map-patches/manifest.json} describing an Archive 5 overlay. */
export interface MapPatchManifest {
  /** Manifest schema version (must equal {@code 1}). */
  readonly schemaVersion: number;
  /** Incremented Archive 5 reference table version advertised in {@code (255, 5)} and {@code (255, 255)}. */
  readonly patchedArchive5Version: number;
  /** Ordered list of verified map-square container overrides. */
  readonly patches: readonly MapPatchEntry[];
}

/** Verified in-memory Archive 5 map-patch overlay ready for {@link CacheStore}. */
export interface LoadedMapPatchOverlay {
  /** Resolved directory containing {@code manifest.json} and {@code l<x>_<z>.dat} containers. */
  readonly dir: string;
  /** Validated manifest metadata. */
  readonly manifest: MapPatchManifest;
  /** Archive 5 {@code groupId -> raw JS5 container bytes} overrides. */
  readonly groupOverrides: ReadonlyMap<number, Uint8Array>;
  /** Packed {@code (mapX << 8) | mapZ} identifiers whose scenery containers are unencrypted overlays. */
  readonly patchedMapSquares: ReadonlySet<number>;
  /** Synthesized {@code (255, 5)} GZIP wire container reflecting patched group CRCs and versions. */
  readonly patchedArchive5Container: Uint8Array;
  /** Parsed patched Archive 5 {@link ReferenceTable}. */
  readonly patchedArchive5Table: ReferenceTable;
}
