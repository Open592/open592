set windows-shell := ["powershell.exe", "-NoLogo", "-NoProfile", "-Command"]

# List all available workspace tasks.
default:
    @just --list

# Configure repository git settings, hooks, and workspace dependencies.
setup:
    node scripts/setup.ts

# Format all source, build, native, and documentation files in place.
fmt:
    node scripts/fmt.ts

# Verify formatting across all languages without modifying files.
fmt-check:
    node scripts/fmt.ts --check

# Run all linters, custom AST rules, and comment policy checks.
lint:
    node scripts/lint.ts

# Typecheck all TypeScript packages using the TypeScript 7 compiler.
typecheck:
    node scripts/typecheck.ts

# Run unit test suites across TypeScript, Java, and native modules.
test:
    node scripts/test.ts

# Build server, client pipeline, native libraries, and documentation.
build:
    node scripts/build.ts

# Run the full verification suite: format, lint, typecheck, tests, and docs build.
check: fmt-check lint typecheck test docs-build

# Start the Astro Starlight documentation server with live reload.
docs-dev:
    pnpm --dir docs-site dev

# Build the static Astro Starlight documentation site.
docs-build:
    pnpm --dir docs-site build

# Remove build outputs and temporary caches.
clean:
    node scripts/clean.ts
