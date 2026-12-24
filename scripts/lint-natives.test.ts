import { describe, expect, it } from "vitest";

import { scanNativeSource } from "./lint-natives.ts";

describe("scanNativeSource", () => {
  it("allows Doxygen comments on public C++ headers", () => {
    const header = "/** Returns monotonic nanoseconds. */\nint64_t monotonic_time() noexcept;\n";
    expect(
      scanNativeSource("natives/jagmisc/include/open592/jagmisc/system_info.hpp", header),
    ).toEqual([]);
  });

  it("rejects C source and .h header files", () => {
    const violations = scanNativeSource("natives/jagmisc/src/clock.c", "int x = 1;\n");
    expect(violations).toHaveLength(1);
    expect(violations[0]?.message).toContain("C++23");
  });

  it("rejects platform #ifdef checks", () => {
    const source = "#if defined(_WIN32)\nint x = 1;\n#endif\n";
    const violations = scanNativeSource("natives/jagmisc/src/clock.cpp", source);
    expect(violations).toHaveLength(1);
    expect(violations[0]?.message).toContain("src/platform/{win32,linux,macos}/");
  });

  it("rejects inline comments, non-doc block comments, and doc comments in .cpp files", () => {
    const source = "// forbidden\n/* forbidden */\n/** also forbidden */\nint x = 1;\n";
    const violations = scanNativeSource("natives/jagmisc/src/clock.cpp", source);
    expect(violations).toHaveLength(3);
  });

  it("allows reasoned open592-lint-ignore bypasses for doc-comments-only and platform-ifdef", () => {
    const source = [
      "// open592-lint-ignore(doc-comments-only): Hardware stride must match Apple Silicon Metal alignment.",
      "/* open592-lint-ignore(doc-comments-only): Multi-line rationale describing",
      " * why this private helper requires 128-byte IOSurface row alignment.",
      " */",
      "// open592-lint-ignore(doc-comments-only): Private helper documents hardware alignment invariants.",
      "/** Private Doxygen helper comment explicitly allowed by preceding bypass. */",
      "int compute() { return 1; }",
      "// open592-lint-ignore(platform-ifdef): Shared macro bridge required for external SDK header.",
      "#if defined(_WIN32)",
      "int y = 2;",
      "#endif",
      "",
    ].join("\n");
    expect(
      scanNativeSource("natives/sw3d/src/platform/macos/calayer_presenter.mm", source),
    ).toEqual([]);
  });

  it("rejects malformed, unreasoned, unknown-rule, or third-party lint bypasses", () => {
    const source = [
      "// open592-lint-ignore(doc-comments-only): short",
      "// open592-lint-ignore(unknown-rule): This rule name does not exist in native linter.",
      "// open592-lint-ignore",
      "// NOLINT(readability-magic-numbers)",
      "",
    ].join("\n");
    const violations = scanNativeSource("natives/sw3d/src/toolkit.cpp", source);
    expect(violations).toHaveLength(4);
    expect(violations[0]?.message).toContain("at least 10 characters");
    expect(violations[1]?.message).toContain("Unknown native lint bypass rule");
    expect(violations[2]?.message).toContain("Invalid lint bypass directive");
    expect(violations[3]?.message).toContain("Third-party inline linter suppression");
  });
});
