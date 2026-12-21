import { mkdtempSync, readFileSync, rmSync, statSync } from "node:fs";
import os from "node:os";
import path from "node:path";

import { afterEach, describe, expect, it } from "vitest";

import type { BuildInfo } from "../packages/logging/src/types.ts";
import { formatBuildInfoArtifact, runBuildInfo } from "./build-info.ts";

const tempDirs: string[] = [];

function createTempDir(): string {
  const dir = mkdtempSync(path.join(os.tmpdir(), "open592-build-info-"));
  tempDirs.push(dir);
  return dir;
}

afterEach(() => {
  while (tempDirs.length > 0) {
    const dir = tempDirs.pop();
    if (dir !== undefined) {
      rmSync(dir, { force: true, recursive: true });
    }
  }
});

describe("scripts/build-info", () => {
  it("formats json, properties, and cpp artifacts for clean and dirty builds", () => {
    const clean: BuildInfo = {
      version: "0.0.1",
      commit: "0123456789abcdef0123456789abcdef01234567",
      dirty: false,
    };
    const dirty: BuildInfo = {
      version: "0.0.1",
      commit: "0123456789abcdef0123456789abcdef01234567",
      dirty: true,
      dirty_hash: "f".repeat(64),
    };

    expect(JSON.parse(formatBuildInfoArtifact(clean, "json"))).toEqual(clean);
    expect(JSON.parse(formatBuildInfoArtifact(dirty, "json"))).toEqual(dirty);

    const cleanProps = formatBuildInfoArtifact(clean, "properties");
    expect(cleanProps).toContain("version=0.0.1\n");
    expect(cleanProps).toContain("dirty=false\n");
    expect(cleanProps).not.toContain("dirty_hash=");

    const dirtyProps = formatBuildInfoArtifact(dirty, "properties");
    expect(dirtyProps).toContain("dirty=true\n");
    expect(dirtyProps).toContain(`dirty_hash=${"f".repeat(64)}\n`);

    const cleanCpp = formatBuildInfoArtifact(clean, "cpp");
    expect(cleanCpp).toContain(".dirty = false,");
    expect(cleanCpp).toContain(".dirty_hash = std::nullopt,");

    const dirtyCpp = formatBuildInfoArtifact(dirty, "cpp");
    expect(dirtyCpp).toContain(".dirty = true,");
    expect(dirtyCpp).toContain(`.dirty_hash = std::string("${"f".repeat(64)}"),`);
  });

  it("skips rewriting unchanged output files to preserve incremental builds", () => {
    const dir = createTempDir();
    const outPath = path.join(dir, "build-info.properties");

    const first = runBuildInfo(outPath, "properties");
    const firstMtime = statSync(outPath).mtimeMs;
    const firstContent = readFileSync(outPath, "utf8");

    const second = runBuildInfo(outPath, "properties");
    const secondMtime = statSync(outPath).mtimeMs;

    expect(second).toEqual(first);
    expect(secondMtime).toBe(firstMtime);
    expect(firstContent).toContain(`version=${first.version}\n`);
  });
});
