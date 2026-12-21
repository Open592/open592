import { mkdtempSync, rmSync, writeFileSync } from "node:fs";
import os from "node:os";
import path from "node:path";

import { afterEach, describe, expect, it } from "vitest";

import { validateCommitMessage } from "./git-commit-msg.ts";

const tempDirs: string[] = [];

function createMessageFile(content: string): string {
  const dir = mkdtempSync(path.join(os.tmpdir(), "open592-commit-msg-"));
  tempDirs.push(dir);
  const filePath = path.join(dir, "COMMIT_EDITMSG");
  writeFileSync(filePath, content, "utf8");
  return filePath;
}

afterEach(() => {
  while (tempDirs.length > 0) {
    const dir = tempDirs.pop();
    if (dir !== undefined) {
      rmSync(dir, { force: true, recursive: true });
    }
  }
});

describe("validateCommitMessage", () => {
  it("accepts a clean commit message from any configured contributor email", () => {
    const file = createMessageFile("Add clean-room Pack200 archive reader\n");
    expect(() => {
      validateCommitMessage(file, {
        authorEmail: "contributor@example.com",
        requiredEmail: "",
      });
    }).not.toThrow();
  });

  it("rejects Co-Authored-By trailers", () => {
    const file = createMessageFile("Add feature\n\nCo-Authored-By: Example <a@example.com>\n");
    expect(() => {
      validateCommitMessage(file, {
        authorEmail: "contributor@example.com",
        requiredEmail: "",
      });
    }).toThrow(/disallowed attribution trailer/u);
  });

  it("enforces optional local open592.requiredEmail when configured", () => {
    const file = createMessageFile("Add feature\n");
    expect(() => {
      validateCommitMessage(file, {
        authorEmail: "other@example.com",
        requiredEmail: "expected@example.com",
      });
    }).toThrow(/Expected git author email/u);
  });
});
