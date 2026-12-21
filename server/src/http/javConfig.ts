/** Parsed top-level settings, messages, and applet parameters from {@code jav_config.ws}. */
export interface ParsedJavConfig {
  /** Top-level {@code key=value} entries such as {@code codebase} and {@code serverlist}. */
  readonly settings: Readonly<Record<string, string>>;
  /** Applet parameters declared via {@code param=key=value}. */
  readonly params: Readonly<Record<string, string>>;
  /** Localized messages declared via {@code msg=key=value}. */
  readonly messages: Readonly<Record<string, string>>;
}

/** Rewrite directives applied to {@code jav_config.ws} at HTTP serve time. */
export interface JavConfigRewriteOptions {
  /** Replacement URL for the {@code codebase=} directive. */
  readonly codebase?: string;
  /** Replacement URL for the {@code serverlist=} directive. */
  readonly serverlist?: string;
  /** Whether to remove {@code param=suppress_sha=...} completely (defaults to {@code true}). */
  readonly stripSuppressSha?: boolean;
  /** Per-parameter overrides where {@code null} removes the line and a string replaces its value. */
  readonly params?: Readonly<Record<string, string | null>>;
}

/** Rewritten {@code jav_config.ws} bytes together with human-readable change annotations. */
export interface RewrittenJavConfig {
  /** Latin-1 encoded configuration bytes ready for HTTP response transmission. */
  readonly bytes: Uint8Array;
  /** List of applied rewrite operations for structured logging. */
  readonly applied: readonly string[];
}

function splitLinesPreservingEndings(
  text: string,
): Array<{ readonly line: string; readonly ending: string }> {
  const result: Array<{ readonly line: string; readonly ending: string }> = [];
  let start = 0;
  for (let i = 0; i < text.length; i += 1) {
    const ch = text[i];
    if (ch === "\r" && text[i + 1] === "\n") {
      result.push({ line: text.slice(start, i), ending: "\r\n" });
      i += 1;
      start = i + 1;
    } else if (ch === "\n") {
      result.push({ line: text.slice(start, i), ending: "\n" });
      start = i + 1;
    }
  }
  if (start < text.length) {
    result.push({ line: text.slice(start), ending: "" });
  }
  return result;
}

/** Parses a {@code jav_config.ws} document into top-level settings, params, and messages. */
export function parseJavConfig(text: string): ParsedJavConfig {
  const settings: Record<string, string> = {};
  const params: Record<string, string> = {};
  const messages: Record<string, string> = {};
  let inServerSection = false;

  for (const rawLine of text.split(/\r?\n/u)) {
    const line = rawLine.trim();
    if (line.length === 0) {
      continue;
    }
    if (line.startsWith("[") && line.endsWith("]")) {
      inServerSection = true;
      continue;
    }
    if (inServerSection) {
      continue;
    }
    const eqIndex = line.indexOf("=");
    if (eqIndex <= 0) {
      continue;
    }
    const key = line.slice(0, eqIndex);
    const value = line.slice(eqIndex + 1);
    if (key === "param") {
      const paramEq = value.indexOf("=");
      if (paramEq > 0) {
        params[value.slice(0, paramEq)] = value.slice(paramEq + 1);
      }
    } else if (key === "msg") {
      const msgEq = value.indexOf("=");
      if (msgEq > 0) {
        messages[value.slice(0, msgEq)] = value.slice(msgEq + 1);
      }
    } else {
      settings[key] = value;
    }
  }

  return { settings, params, messages };
}

/** Rewrites {@code codebase}, {@code serverlist}, and {@code param=} entries in {@code jav_config.ws}. */
export function rewriteJavConfig(
  rawBytes: Uint8Array,
  options: JavConfigRewriteOptions,
): RewrittenJavConfig {
  const stripSuppressSha = options.stripSuppressSha ?? true;
  const paramOverrides: Record<string, string | null> = { ...options.params };
  if (stripSuppressSha && !Object.hasOwn(paramOverrides, "suppress_sha")) {
    paramOverrides["suppress_sha"] = null;
  }

  const text = Buffer.from(rawBytes.buffer, rawBytes.byteOffset, rawBytes.byteLength).toString(
    "latin1",
  );
  const outLines: string[] = [];
  const applied: string[] = [];
  let inServerSection = false;

  for (const { line, ending } of splitLinesPreservingEndings(text)) {
    const trimmed = line.trim();
    if (trimmed.startsWith("[") && trimmed.endsWith("]")) {
      inServerSection = true;
      outLines.push(`${line}${ending}`);
      continue;
    }
    if (!inServerSection && options.codebase !== undefined && line.startsWith("codebase=")) {
      outLines.push(`codebase=${options.codebase}${ending}`);
      applied.push(`codebase=${options.codebase}`);
      continue;
    }
    if (!inServerSection && options.serverlist !== undefined && line.startsWith("serverlist=")) {
      outLines.push(`serverlist=${options.serverlist}${ending}`);
      applied.push(`serverlist=${options.serverlist}`);
      continue;
    }
    if (!inServerSection && line.startsWith("param=")) {
      const rest = line.slice("param=".length);
      const eqIdx = rest.indexOf("=");
      const paramKey = eqIdx === -1 ? rest : rest.slice(0, eqIdx);
      if (Object.hasOwn(paramOverrides, paramKey)) {
        const replacement = paramOverrides[paramKey];
        if (replacement === null) {
          applied.push(`${paramKey} removed`);
          continue;
        }
        if (replacement !== undefined) {
          outLines.push(`param=${paramKey}=${replacement}${ending}`);
          applied.push(`${paramKey}=${replacement}`);
          continue;
        }
      }
    }
    outLines.push(`${line}${ending}`);
  }

  const encoded = Buffer.from(outLines.join(""), "latin1");
  return {
    bytes: new Uint8Array(encoded.buffer, encoded.byteOffset, encoded.byteLength),
    applied,
  };
}
