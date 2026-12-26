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

# Print the canonical project version, git commit, and dirty checkout hash.
build-info:
    node scripts/build-info.ts

# Run the full verification suite: format, lint, typecheck, tests, and docs build.
check: fmt-check lint typecheck test docs-build

# Start the Astro Starlight documentation server with live reload.
docs-dev:
    pnpm --dir docs-site dev

# Build the static Astro Starlight documentation site.
docs-build:
    pnpm --dir docs-site build

# Start the standalone TypeScript revision 592 Coordinator service.
coordinator:
    node services/coordinator/src/main.ts

# Start a standalone TypeScript revision 592 Game World connected to a remote Coordinator.
world:
    node services/world/src/main.ts

# Start the local two-world WTQA dev cluster (World 1 :40001 Members, World 2 :40002 Free, HTTP :8000).
server *args:
    node server/src/main.ts {{ args }}

# Start the single-world LIVE server preset (modewhere=0 on :43594 and HTTP :8000).
server-live:
    node server/src/main.ts --preset single-live

# Verify SHA-256 checksums across the immutable revision 592 binary corpus.
client-verify *args:
    node scripts/client.ts verify {{ args }}

# Build the transformed JDK 27 revision 592 client and SignLink archives.
client-build *args:
    node scripts/client.ts build {{ args }}

# Decompile transformed revision 592 client classes using Vineflower.
client-decompile *args:
    node scripts/client.ts decompile {{ args }}

# Deobfuscate, remap, and emit clean revision 592 Java sources with Javadoc.
client-deob *args:
    node scripts/client.ts deob {{ args }}

# Run the full Stage 0-6 deobfuscation, decompilation, and JDK 27 recompilation pipeline.
client-recompile *args:
    node scripts/client.ts recompile {{ args }}

# Validate revision 592 YAML mappings against bytecode and NativeAbiGuard rules.
client-validate-mappings *args:
    node scripts/client.ts validate-mappings {{ args }}

# Build and launch the revision 592 desktop client on JDK 27.
client-run *args:
    node scripts/client.ts run {{ args }}

# Remove build outputs and temporary caches.
clean:
    node scripts/clean.ts
