import { existsSync, readFileSync } from "node:fs";
import { glob } from "node:fs/promises";
import { registerHooks } from "node:module";
import path from "node:path";
import { pathToFileURL } from "node:url";

import { resolveRepoRoot } from "./lib/proc.ts";

const MERMAID_FENCE_PATTERN = /^([ \t]*)(`{3,})mermaid[ \t]*$/u;
const DOMPURIFY_STUB_URL = "virtual:open592-dompurify-stub";
const DOMPURIFY_STUB_SOURCE =
  "export default { sanitize: (value) => value, addHook() {}, removeAllHooks() {}, setConfig() {} };";

/** Extracted fenced Mermaid code block and its 1-based starting line in Markdown. */
export interface MermaidBlock {
  /** One-based line number of the opening ```mermaid fence. */
  readonly line: number;
  /** Raw Mermaid diagram source inside the fence. */
  readonly source: string;
}

/** Syntax or parser violation reported for a Mermaid diagram in documentation. */
export interface MermaidLintViolation {
  /** Repository-relative path to the Markdown file. */
  readonly file: string;
  /** One-based line number of the failing Mermaid fence. */
  readonly line: number;
  /** Parser diagnostic message describing the syntax failure. */
  readonly message: string;
}

/** Minimal contract matching Mermaid's runtime parser API. */
export interface MermaidParser {
  /** Initializes Mermaid parser configuration prior to parsing diagrams. */
  initialize(config: Readonly<Record<string, unknown>>): void;
  /** Parses Mermaid source text and rejects on syntax errors. */
  parse(text: string): Promise<unknown>;
}

let cachedParserPromise: Promise<MermaidParser> | undefined;
let hooksRegistered = false;

function isMermaidParser(value: unknown): value is MermaidParser {
  if (typeof value !== "object" || value === null) {
    return false;
  }
  const initialize: unknown = Reflect.get(value, "initialize");
  const parse: unknown = Reflect.get(value, "parse");
  return typeof initialize === "function" && typeof parse === "function";
}

function registerDomPurifyStub(): void {
  if (hooksRegistered) {
    return;
  }
  registerHooks({
    resolve(specifier, context, nextResolve) {
      if (specifier === "dompurify") {
        return { shortCircuit: true, url: DOMPURIFY_STUB_URL };
      }
      return nextResolve(specifier, context);
    },
    load(url, context, nextLoad) {
      if (url === DOMPURIFY_STUB_URL) {
        return {
          shortCircuit: true,
          format: "module",
          source: DOMPURIFY_STUB_SOURCE,
        };
      }
      return nextLoad(url, context);
    },
  });
  hooksRegistered = true;
}

/** Loads and initializes the workspace's installed Mermaid parser for headless syntax validation. */
export function loadWorkspaceMermaidParser(
  repoRoot: string = resolveRepoRoot(),
): Promise<MermaidParser> {
  if (cachedParserPromise !== undefined) {
    return cachedParserPromise;
  }

  const mermaidCorePath = path.join(
    repoRoot,
    "docs-site",
    "node_modules",
    "mermaid",
    "dist",
    "mermaid.core.mjs",
  );
  if (!existsSync(mermaidCorePath)) {
    return Promise.reject(
      new Error(
        `Mermaid parser not found at ${mermaidCorePath}. Run "pnpm --dir docs-site install" first.`,
      ),
    );
  }

  registerDomPurifyStub();
  cachedParserPromise = (async (): Promise<MermaidParser> => {
    const imported: unknown = await import(pathToFileURL(mermaidCorePath).href);
    const defaultExport: unknown =
      typeof imported === "object" && imported !== null
        ? Reflect.get(imported, "default")
        : undefined;
    if (!isMermaidParser(defaultExport)) {
      throw new Error(`Invalid Mermaid module exported from ${mermaidCorePath}.`);
    }
    defaultExport.initialize({ startOnLoad: false, securityLevel: "strict" });
    return defaultExport;
  })();

  return cachedParserPromise;
}

/** Extracts all fenced Mermaid diagram blocks from a Markdown document. */
export function extractMermaidBlocks(content: string): readonly MermaidBlock[] {
  const normalized = content.replaceAll("\r\n", "\n");
  const lines = normalized.split("\n");
  const blocks: MermaidBlock[] = [];

  let activeFence: string | undefined;
  let activeStartLine = 0;
  let buffer: string[] = [];

  for (let index = 0; index < lines.length; index += 1) {
    const line = lines[index] ?? "";
    if (activeFence === undefined) {
      const match = MERMAID_FENCE_PATTERN.exec(line);
      if (match !== null) {
        activeFence = match[2];
        activeStartLine = index + 1;
        buffer = [];
      }
      continue;
    }

    if (line.trim() === activeFence) {
      blocks.push({
        line: activeStartLine,
        source: buffer.join("\n"),
      });
      activeFence = undefined;
      buffer = [];
      continue;
    }

    buffer.push(line);
  }

  if (activeFence !== undefined) {
    blocks.push({
      line: activeStartLine,
      source: buffer.join("\n"),
    });
  }

  return blocks;
}

function formatParseError(error: unknown): string {
  if (error instanceof Error) {
    return error.message.trim();
  }
  return String(error).trim();
}

/** Parses every Mermaid diagram in a Markdown document and returns any syntax violations. */
export async function validateMermaidBlocks(
  file: string,
  content: string,
  parser?: MermaidParser,
): Promise<readonly MermaidLintViolation[]> {
  const blocks = extractMermaidBlocks(content);
  if (blocks.length === 0) {
    return [];
  }

  const activeParser = parser ?? (await loadWorkspaceMermaidParser());
  return blocks.reduce<Promise<readonly MermaidLintViolation[]>>(async (previous, block) => {
    const violations = await previous;
    try {
      await activeParser.parse(block.source);
      return violations;
    } catch (error) {
      return [
        ...violations,
        {
          file,
          line: block.line,
          message: `Invalid Mermaid diagram: ${formatParseError(error)}`,
        },
      ];
    }
  }, Promise.resolve([]));
}

/** Validates all Mermaid diagrams across README.md and docs/ Markdown files. */
export async function lintMermaidDiagrams(repoRoot: string = resolveRepoRoot()): Promise<void> {
  const candidates: string[] = [];
  if (existsSync(path.join(repoRoot, "README.md"))) {
    candidates.push("README.md");
  }
  for await (const relativeFile of glob("docs/**/*.md", { cwd: repoRoot })) {
    candidates.push(relativeFile.replaceAll("\\", "/"));
  }
  candidates.sort();

  const violations = await candidates.reduce<Promise<readonly MermaidLintViolation[]>>(
    async (previous, relativeFile) => {
      const collected = await previous;
      const content = readFileSync(path.join(repoRoot, relativeFile), "utf8");
      const fileViolations = await validateMermaidBlocks(relativeFile, content);
      return [...collected, ...fileViolations];
    },
    Promise.resolve([]),
  );

  if (violations.length > 0) {
    for (const violation of violations) {
      console.error(`${violation.file}:${violation.line}: ${violation.message}`);
    }
    throw new Error(`Found ${violations.length} Mermaid syntax violation(s).`);
  }
}

if (import.meta.main) {
  await lintMermaidDiagrams();
}
