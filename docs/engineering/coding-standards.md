---
title: Coding Standards and Linting
description: Opinionated formatting, custom AST linters, and the doc-comments-only policy across TypeScript, Java, and C/C++.
---

## Single Source of Truth: Doc Comments Only

Open592 enforces a strict **doc-comments-only** policy across every language in the monorepo:

- **Allowed:** Structured API documentation comments (`/** ... */` JSDoc, Javadoc, or Doxygen) attached immediately to **public or exported API declarations**, plus recipe doc comments immediately above `justfile` recipes.
- **Forbidden:** All inline `//` comments, all non-doc `/* ... */` block comments, all doc comments on private/internal helpers or inside function bodies, all HTML comments in Markdown docs, and all inline linter/compiler suppression comments (`// @ts-ignore`, `// oxlint-disable`, `CHECKSTYLE:OFF`).

All behavioral explanations, protocol details, architecture decisions, and invariants belong in `docs/` where they stay structured, searchable, and reviewed as one unified specification.

## Language Toolchains

### TypeScript (`packages/`, `server/`, `scripts/`, `tools/`)

- **Compiler:** TypeScript 7 (`tsc`, native Go compiler) targeting `ES2026` with maximum strict conformance (`strict`, `exactOptionalPropertyTypes`, `noUncheckedIndexedAccess`, `noUncheckedSideEffectImports`, `noImplicitOverride`, `noPropertyAccessFromIndexSignature`, `noFallthroughCasesInSwitch`, `noImplicitReturns`, `noUnusedLocals`, `noUnusedParameters`, `allowUnreachableCode: false`, `allowUnusedLabels: false`, `forceConsistentCasingInFileNames`, `moduleDetection: "force"`, `useDefineForClassFields`, `libReplacement: false`, `verbatimModuleSyntax`, `erasableSyntaxOnly`, `isolatedModules`, `isolatedDeclarations`, `stableTypeOrdering`, and `skipLibCheck: false`).
- **Formatter:** `oxfmt` (`.oxfmtrc.json`, 2-space indent, 100-column width, LF endings, double quotes, semicolons, trailing commas).
- **Standard JavaScript first, erasable types only:** Prefer native ECMAScript features over pre-ES TypeScript syntax—native `#private` fields and methods instead of `private`, default-public class members instead of `public`, ES modules instead of `namespace`, `as const` objects/unions instead of `enum`, explicit fields instead of parameter properties, and `node:` imports. TypeScript syntax is reserved for erasable static contracts (`interface`, `type`, `readonly`, generics, `satisfies`, `import type`).
- **Linter:** `oxlint --type-aware --deny-warnings` powered by `oxlint-tsgolint` (enforcing type-aware rules including `no-floating-promises`, `no-misused-promises`, `no-unsafe-*`, `no-non-null-assertion`, `strict-boolean-expressions`, `switch-exhaustiveness-check`, `consistent-type-assertions`, `triple-slash-reference`, and `explicit-module-boundary-types`) plus the custom JS plugin `tools/lint/oxlint-plugin-open592.mjs`:
  - `open592/doc-comments-only`: Enforces JSDoc-only on exported/public APIs and bans inline suppressions.
  - `open592/require-public-jsdoc`: Requires JSDoc on every exported declaration and public class member.
  - `open592/no-ts-accessibility`: Bans TypeScript `private` and `public` modifiers in favor of native JS `#private` and default-public members.
  - `open592/no-timers-in-engine`: Forbids `setTimeout` and `setInterval` inside `server/src/engine/`.

### Java (`client/`)

- **Toolchain:** JDK 27 with Gradle 9.9.4.
- **Formatter:** Spotless with the pinned Eclipse JDT profile (`client/config/formatter/eclipse-java-formatter.xml`, 4-space indent, 100-column width, LF endings). Eclipse JDT ships its own parser and remains immune to internal `javac` AST churn across major JDK upgrades.
- **Linters:**
  - **Checkstyle** (`client/config/checkstyle/checkstyle.xml`) with custom AST rule `org.open592.lint.DocCommentsOnlyCheck` in `:lint-rules`, plus `MissingJavadocType`, `MissingJavadocMethod`, and `IllegalImport` forbidding `java.applet.*`, `java.util.jar.Pack200`, `sun.*`, `com.sun.*`, and `netscape.javascript.*`.
  - **Error Prone** (`javac` compiler plugin) for type-aware bug detection.
  - **ArchUnit** tests verifying module boundaries (for example, clean-room runtime modules never depend on pipeline libraries).

### C++ (`natives/`)

- **Standard:** Pure **C++23** (`-std=c++23` / `/std:c++23preview`, compiler extensions off, no C files), compiled with warnings-as-errors (`/W4 /WX /permissive-` on MSVC, `-Wall -Wextra -Wpedantic -Werror` on Clang/GCC). Objective-C++ (`.mm`) is restricted to `src/platform/macos/`.
- **Platform separation:** OS-specific code lives strictly under `src/platform/{win32,linux,macos}/` selected by `open592_add_platform_sources()` in CMake; platform `#ifdef` directives are forbidden.
- **Formatter:** `clang-format` (`.clang-format`, `Standard: Latest`, 4-space indent, 100-column width, `FixNamespaceComments: false`).
- **Linters:** `clang-tidy` (`.clang-tidy`, `WarningsAsErrors: '*'`) and `scripts/lint-natives.ts` enforcing C++23-only files, zero platform `#ifdef`s, and Doxygen-only comments on `include/**/*.hpp` public headers.

### Build Files and Documentation

- `justfile` is verified with `just --fmt --check` and `scripts/lint-repo.ts` (every recipe must have a doc comment; no stray comments).
- `CMakeLists.txt` files forbid inline comments; build architecture lives in `docs/`.
- Markdown documentation is verified with `markdownlint-cli2`, `scripts/lint-repo.ts` (LF only, zero HTML comments), and `scripts/lint-mermaid.ts` (`mermaid.parse` syntax validation for all fenced Mermaid diagrams).
