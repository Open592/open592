import { readFileSync } from "node:fs";
import process from "node:process";

import { resolveRepoRoot, runCommand } from "./lib/proc.ts";

const FORBIDDEN_TRAILER_PATTERN = /^(co-authored-by|generated-by|assisted-by)\s*:/imu;

function readGitConfig(key: string): string {
  const result = runCommand("git", ["config", "--get", key], {
    cwd: resolveRepoRoot(),
    capture: true,
    allowFailure: true,
  });
  return result.status === 0 ? result.stdout.trim() : "";
}

/** Optional validation overrides for {@link validateCommitMessage}. */
export interface CommitValidationOptions {
  /** Author email address to verify; defaults to GIT_AUTHOR_EMAIL or git config user.email. */
  readonly authorEmail?: string;
  /** Optional required email address; defaults to git config open592.requiredEmail when set. */
  readonly requiredEmail?: string;
}

/** Validates a commit message file and optional local author-email guard against repository policy. */
export function validateCommitMessage(
  messagePath: string,
  options: CommitValidationOptions = {},
): void {
  const rawMessage = readFileSync(messagePath, "utf8");
  const effectiveLines = rawMessage
    .split("\n")
    .filter((line) => !line.startsWith("#"))
    .map((line) => line.replace(/\r$/u, ""));

  const subject = effectiveLines[0]?.trim() ?? "";
  if (subject.length === 0) {
    throw new Error("Commit message subject line must not be empty.");
  }

  const body = effectiveLines.join("\n");
  if (FORBIDDEN_TRAILER_PATTERN.test(body)) {
    throw new Error("Commit message contains a disallowed attribution trailer.");
  }

  const envEmail = process.env["GIT_AUTHOR_EMAIL"]?.trim();
  const configuredEmail =
    options.authorEmail ??
    (envEmail !== undefined && envEmail.length > 0 ? envEmail : readGitConfig("user.email"));

  if (configuredEmail.length === 0) {
    throw new Error("Git author email must be configured before committing.");
  }

  const requiredEmail = options.requiredEmail ?? readGitConfig("open592.requiredEmail");
  if (requiredEmail.length > 0 && configuredEmail !== requiredEmail) {
    throw new Error(`Expected git author email "${requiredEmail}", found "${configuredEmail}".`);
  }
}

if (import.meta.main) {
  const messagePath = process.argv[2];
  if (messagePath === undefined || messagePath.length === 0) {
    throw new Error("Usage: node scripts/git-commit-msg.ts <commit-msg-file>");
  }
  validateCommitMessage(messagePath);
}
