# Open592 Agent Guidelines

- **Keep `docs/` in sync:** Whenever code, packages, services, protocols, schemas, or build commands change, update the corresponding documentation under `docs/` in the same changeset. `docs/` is the single source of truth rendered by `docs-site/`.
- **Doc-comments-only policy:** Only JSDoc/Javadoc/Doxygen comments on exported or public APIs are allowed. Do not add inline `//` comments or blanket linter suppressions; use `open592-lint-ignore(<rule>): <reason>` only for non-obvious invariants. Put architectural and behavioral explanations in `docs/`.
- **Workspace boundaries:**
  - `packages/protocol/`, `packages/engine/`, and `packages/content/` are pure, transport-free, and timer-free (`open592/no-timers-in-engine` + `open592/layer-boundaries`).
  - `packages/engine/` owns the deterministic simulation kernel (`World`, `Player`, `ActionQueue`, `ContentRegistrar`, `Coord`, collision, pathfinding, symbols) and never imports content, services, or sockets.
  - `packages/content/` owns gameplay modules and dev tools backed by strict YAML 1.2 symbol/location tables under `data/`, never importing sockets or `services/*`.
  - `packages/coordinator-api/` encapsulates `capnweb` and `ws`; consumers depend only on its exported TypeScript contracts.
  - `packages/storage/` is owned exclusively by the Coordinator service; game worlds never access SQL directly.
  - `open592-nonfree/` is an external read-only corpus verified by Stage 0 SHA-256 checksums.
- **Verification & commits:** Always run toolchains via `mise exec -- ...` (`mise exec -- just fmt && mise exec -- just check`) before committing, and invoke `mise exec -- git commit` so git hooks resolve `pnpm`.
