import { describe, expect, it } from "vitest";

import { extractMermaidBlocks, validateMermaidBlocks } from "./lint-mermaid.ts";

describe("lint-mermaid", () => {
  it("extracts fenced Mermaid blocks with 1-based line numbers and ignores other fences", () => {
    const markdown = [
      "# Title",
      "```ts",
      "const x = 1;",
      "```",
      "```mermaid",
      "flowchart LR",
      "  A --> B",
      "```",
      "```mermaid",
      "sequenceDiagram",
      "  C->>S: ping",
      "```",
    ].join("\n");

    const blocks = extractMermaidBlocks(markdown);
    expect(blocks).toHaveLength(2);
    expect(blocks[0]).toEqual({ line: 5, source: "flowchart LR\n  A --> B" });
    expect(blocks[1]).toEqual({ line: 9, source: "sequenceDiagram\n  C->>S: ping" });
  });

  it("accepts valid flowchart and sequenceDiagram blocks", async () => {
    const markdown = [
      "```mermaid",
      "flowchart TD",
      '  A["Client"] -->|"TCP :43594"| B["Server"]',
      "```",
      "```mermaid",
      "sequenceDiagram",
      "  participant C as Client",
      "  participant S as Server",
      "  Note over C,S: Client->Server ISAAC = seed, Server->Client ISAAC = seed + 50",
      "  S-->>C: OK",
      "```",
    ].join("\n");

    const violations = await validateMermaidBlocks("docs/example.md", markdown);
    expect(violations).toEqual([]);
  });

  it("rejects semicolons inside sequenceDiagram notes and messages", async () => {
    const markdown = [
      "```mermaid",
      "sequenceDiagram",
      "  participant C as Client",
      "  participant S as Server",
      "  Note over C,S: Client->Server ISAAC = isaacSeed[4]; Server->Client ISAAC = isaacSeed[4] + 50",
      "  S-->>C: [2] OK",
      "```",
    ].join("\n");

    const violations = await validateMermaidBlocks("docs/architecture/networking.md", markdown);
    expect(violations).toHaveLength(1);
    expect(violations[0]?.line).toBe(1);
    expect(violations[0]?.message).toContain("Parse error");
  });

  it("rejects malformed flowchart syntax", async () => {
    const markdown = ["```mermaid", "flowchart TD", "  A --> --> B", "```"].join("\n");

    const violations = await validateMermaidBlocks("docs/broken.md", markdown);
    expect(violations).toHaveLength(1);
    expect(violations[0]?.message).toContain("Invalid Mermaid diagram");
  });
});
