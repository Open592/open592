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
});
