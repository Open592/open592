import { existsSync, mkdirSync, readFileSync, writeFileSync } from "node:fs";
import path from "node:path";
import process from "node:process";

import { computeBuildInfo } from "../packages/logging/src/build-info.ts";
import type { BuildInfo } from "../packages/logging/src/types.ts";
import { resolveRepoRoot } from "./lib/proc.ts";

/** Supported output formats emitted by {@link formatBuildInfoArtifact}. */
export type BuildInfoOutputFormat = "json" | "properties" | "cpp";

function escapeCppString(value: string): string {
  return value.replaceAll("\\", "\\\\").replaceAll('"', '\\"');
}

function parseOutputFormat(raw: string | undefined): BuildInfoOutputFormat {
  if (raw === undefined || raw === "json") {
    return "json";
  }
  if (raw === "properties" || raw === "cpp") {
    return raw;
  }
  throw new Error(`Unsupported build-info format '${raw}'. Expected json, properties, or cpp.`);
}

/** Formats canonical {@link BuildInfo} as JSON, Java properties, or a C++23 source unit. */
export function formatBuildInfoArtifact(
  info: BuildInfo,
  format: BuildInfoOutputFormat = "json",
): string {
  if (format === "json") {
    return `${JSON.stringify(info, null, 2)}\n`;
  }
  if (format === "properties") {
    const lines = [
      `version=${info.version}`,
      `commit=${info.commit}`,
      `dirty=${String(info.dirty)}`,
    ];
    if (info.dirty && info.dirty_hash !== undefined) {
      lines.push(`dirty_hash=${info.dirty_hash}`);
    }
    return `${lines.join("\n")}\n`;
  }
  const dirtyLiteral = info.dirty ? "true" : "false";
  const dirtyHashLiteral =
    info.dirty && info.dirty_hash !== undefined
      ? `std::string("${escapeCppString(info.dirty_hash)}")`
      : "std::nullopt";
  return [
    '#include "open592/logging/logger.hpp"',
    "",
    "namespace open592::logging {",
    "",
    "const BuildInfo& current_build_info() noexcept {",
    "    static const BuildInfo info{",
    `        .version = "${escapeCppString(info.version)}",`,
    `        .commit = "${escapeCppString(info.commit)}",`,
    `        .dirty = ${dirtyLiteral},`,
    `        .dirty_hash = ${dirtyHashLiteral},`,
    "    };",
    "    return info;",
    "}",
    "",
    "}",
    "",
  ].join("\n");
}

/** Computes and writes canonical Open592 build identity in the requested format, skipping unchanged rewrites. */
export function runBuildInfo(
  outputPath?: string,
  format: BuildInfoOutputFormat = "json",
  repoRoot?: string,
): BuildInfo {
  const resolvedRoot = repoRoot === undefined ? resolveRepoRoot() : path.resolve(repoRoot);
  const info = computeBuildInfo(resolvedRoot);
  const serialized = formatBuildInfoArtifact(info, format);
  if (outputPath === undefined) {
    process.stdout.write(serialized);
  } else {
    const resolvedOut = path.resolve(process.cwd(), outputPath);
    mkdirSync(path.dirname(resolvedOut), { recursive: true });
    const unchanged = existsSync(resolvedOut) && readFileSync(resolvedOut, "utf8") === serialized;
    if (!unchanged) {
      writeFileSync(resolvedOut, serialized, "utf8");
    }
  }
  return info;
}

function readFlagValue(argv: readonly string[], flag: string): string | undefined {
  const index = argv.indexOf(flag);
  if (index < 0) {
    return undefined;
  }
  return argv[index + 1];
}

if (import.meta.main) {
  const outArg = readFlagValue(process.argv, "--out");
  const formatArg = parseOutputFormat(readFlagValue(process.argv, "--format"));
  const rootArg = readFlagValue(process.argv, "--root");
  runBuildInfo(outArg, formatArg, rootArg);
}
