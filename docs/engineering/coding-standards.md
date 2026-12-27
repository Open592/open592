---
title: Coding Standards and Linting
description: Opinionated formatting, custom AST linters, and the doc-comments-only policy across TypeScript, Java, and C/C++.
---

## Single Source of Truth: Doc Comments Only

Open592 enforces a strict **doc-comments-only** policy across every language in the monorepo:

- **Allowed:** Structured API documentation comments (`/** ... */` JSDoc, Javadoc, or Doxygen) attached immediately to **public or exported API declarations**, recipe doc comments immediately above `justfile` recipes, and explicit reasoned policy bypasses using `open592-lint-ignore(<rule>): <reason>`.
- **Forbidden:** Unjustified inline `//` comments, non-doc `/* ... */` block comments, un-bypassed doc comments on private/internal helpers or inside function bodies, HTML comments in Markdown docs, and third-party blanket suppressions (`// @ts-ignore`, `// oxlint-disable`, `CHECKSTYLE:OFF`, `NOLINT`).

### Reasoned Lint Bypasses

When an internal invariant (such as hardware alignment constraints or protocol quirks) must be documented in place, use an explicit reasoned bypass directive rather than distorting public APIs or disabling linters globally:

- **Format:** `// open592-lint-ignore(<rule>): <reason>` or `/* open592-lint-ignore(<rule>): <reason> */` (and `# open592-lint-ignore(cmake-comments): <reason>` in CMake files).
- **Mandatory rationale:** Every directive must name a recognized rule and include a descriptive reason of at least 10 characters; malformed, short, or unknown-rule directives fail lint.
- **Supported rules:**
  - **TypeScript (`oxlint`):** `doc-comments-only`, `require-public-jsdoc`, `no-ts-accessibility`, `no-timers-in-engine`, `import-order`, `layer-boundaries`
  - **Java (`Checkstyle`):** `doc-comments-only`
  - **Native C++/ObjC++ (`lint-natives.ts`):** `doc-comments-only`, `platform-ifdef`
  - **CMake (`lint-repo.ts`):** `cmake-comments`
- **Scope:** A `doc-comments-only` bypass authorizes the comment itself and any `/** ... */` doc comment on the immediately following line; all other rule bypasses apply only to the immediately following line.

All behavioral explanations, protocol details, architecture decisions, and invariants belong in `docs/` where they stay structured, searchable, and reviewed as one unified specification.

## Language Toolchains

### TypeScript (`packages/`, `services/`, `server/`, `scripts/`, `tools/`)

- **Compiler:** TypeScript 7 (`tsc`, native Go compiler) targeting `ES2026` with maximum strict conformance (`strict`, `exactOptionalPropertyTypes`, `noUncheckedIndexedAccess`, `noUncheckedSideEffectImports`, `noImplicitOverride`, `noPropertyAccessFromIndexSignature`, `noFallthroughCasesInSwitch`, `noImplicitReturns`, `noUnusedLocals`, `noUnusedParameters`, `allowUnreachableCode: false`, `allowUnusedLabels: false`, `forceConsistentCasingInFileNames`, `moduleDetection: "force"`, `useDefineForClassFields`, `libReplacement: false`, `verbatimModuleSyntax`, `erasableSyntaxOnly`, `isolatedModules`, `isolatedDeclarations`, `stableTypeOrdering`, and `skipLibCheck: false`, with a scoped `skipLibCheck: true` override on packages transitively referencing upstream `capnweb` `.d.ts` files (`packages/coordinator-api`, `services/coordinator`, `services/world`, and `server`)).
- **Formatter:** `oxfmt` (`.oxfmtrc.json`, 2-space indent, 100-column width, LF endings, double quotes, semicolons, trailing commas, and `sortImports` grouping external dependencies, `@open592/` workspace packages, and local relative imports with blank lines between groups).
- **Standard JavaScript first, erasable types only:** Prefer native ECMAScript features over pre-ES TypeScript syntax—native `#private` fields and methods instead of `private`, default-public class members instead of `public`, ES modules instead of `namespace`, `as const` objects/unions instead of `enum`, explicit fields instead of parameter properties, and `node:` imports. TypeScript syntax is reserved for erasable static contracts (`interface`, `type`, `readonly`, generics, `satisfies`, `import type`).
- **Linter:** `oxlint --type-aware --deny-warnings` powered by `oxlint-tsgolint` (enforcing type-aware rules including `no-floating-promises`, `no-misused-promises`, `no-unsafe-*`, `no-non-null-assertion`, `strict-boolean-expressions`, `switch-exhaustiveness-check`, `consistent-type-assertions`, `triple-slash-reference`, and `explicit-module-boundary-types`) plus the custom JS plugin `tools/lint/oxlint-plugin-open592.mjs`:
  - `open592/doc-comments-only`: Enforces JSDoc-only on exported/public APIs and bans inline suppressions.
  - `open592/require-public-jsdoc`: Requires JSDoc on every exported declaration and public class member.
  - `open592/no-ts-accessibility`: Bans TypeScript `private` and `public` modifiers in favor of native JS `#private` and default-public members.
  - `open592/no-timers-in-engine`: Forbids `setTimeout` and `setInterval` inside `packages/protocol/src/`, `packages/engine/src/`, `packages/content/src/`, `services/world/src/engine/`, and `server/src/engine/`.
  - `open592/import-order`: Enforces import group order—external dependencies (Node builtins and npm packages), `@open592/` project packages, then local relative imports—separated by blank lines.
  - `open592/layer-boundaries`: Enforces one-way workspace dependency direction across `protocol`, `engine`, `content`, and `world`, and bans raw socket/HTTP/`ws`/`capnweb` imports (`node:net`, `node:http`, `node:https`, `ws`, `capnweb`) inside pure layers (see [Monorepo Architecture](/architecture/monorepo/) and [Content and Engine Architecture](/architecture/content-and-engine/)):
    - `@open592/protocol`: workspace imports restricted to `@open592/logging`; transport I/O forbidden.
    - `@open592/engine`: workspace imports restricted to `@open592/protocol`, `@open592/logging`; transport I/O forbidden.
    - `@open592/content`: workspace imports restricted to `@open592/engine`, `@open592/protocol`, `@open592/logging`; transport I/O forbidden.
    - `@open592/world`: forbidden from importing `@open592/storage`, `ws`, or `capnweb` directly.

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

- `justfile` is verified with `just --fmt --check --unstable` and `scripts/lint-repo.ts` (every recipe must have a doc comment; no stray comments).
- Root `VERSION` synchronization across `package.json`, every `packages/*/package.json`, every `services/*/package.json`, and `server/package.json` is enforced by `scripts/lint-repo.ts`.
- `CMakeLists.txt` files forbid inline comments; build architecture lives in `docs/`.
- Markdown documentation is verified with `markdownlint-cli2`, `scripts/lint-repo.ts` (LF only, zero HTML comments), and `scripts/lint-mermaid.ts` (`mermaid.parse` syntax validation for all fenced Mermaid diagrams).
