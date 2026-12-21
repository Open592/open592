# Open592

Clean-room revision 592 game server, deterministic client deobfuscation pipeline, and cross-platform 64-bit native libraries.

![Open592 revision 592 client running live in TzHaar City](docs/assets/screenshot-tzhaar.jpg)

## Layout

- `server/` — TypeScript 7 (Node 26 LTS) game server, JS5 file server, and login pipeline.
- `client/` — Java 27 (Gradle 9.9) clean-room runtime (`applet`, `pack200`), deobfuscation pipeline, mappings, and patches.
- `natives/` — C++23 (CMake) 64-bit native library rewrites (`jagmisc`, `jaggl`, `browsercontrol`, `sw3d`).
- `scripts/` — Platform-independent Node 26 native TypeScript automation and policy linters.
- `docs/` — Single source of truth for behavioral, architectural, and build documentation.
- `docs-site/` — Astro Starlight documentation generator.

## Quick Start

```sh
mise trust
mise install
just setup
just check
```

See [docs/getting-started/development-environment.md](docs/getting-started/development-environment.md) for platform prerequisites and [docs/engineering/build-system.md](docs/engineering/build-system.md) for build commands.
