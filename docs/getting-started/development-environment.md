---
title: Development Environment
description: Setting up identical toolchains and git hygiene on Windows, Linux, and macOS.
---

## Prerequisites

Install `mise` on your platform so every machine resolves the exact tool versions pinned in `mise.toml`:

- **Windows 11:** `winget install --exact --id jdx.mise`
- **macOS:** `brew install mise` (requires `mise >= 2026.5.0` for pnpm 12 macOS assets; upgrade with `brew upgrade mise`)
- **Ubuntu Linux:** Follow the official `mise` apt repository instructions

Native C/C++ builds also require CMake and a system compiler toolchain:

- **Windows 11:** Visual Studio 2022 (MSVC) + LLVM (`clang-format`, `clang-tidy`)
- **Ubuntu Linux:** `build-essential`, `cmake`, `clang-format`, `clang-tidy`
- **macOS Apple Silicon:** Xcode Command Line Tools, `brew install cmake llvm`

## Pinned Toolchains

`mise.toml` pins the exact versions used locally and in CI:

| Tool    | Pinned Version               | Role                                                       |
| ------- | ---------------------------- | ---------------------------------------------------------- |
| Java    | Eclipse Temurin `27.0.1.1+4` | Client pipeline, clean-room runtime, Gradle 9.9.4          |
| Node.js | `26.15.1` (LTS)              | TypeScript server runtime, native `.ts` automation scripts |
| pnpm    | `12.30.1`                    | TypeScript workspace package manager                       |
| just    | `1.60.0`                     | Cross-platform top-level command runner                    |

## First-Time Repository Setup

Run these commands from the repository root after cloning:

```sh
mise trust
mise install
just setup
```

`just setup` configures contributor-neutral, repository-local Git settings so line endings and hooks behave identically across Windows, Linux, and macOS without altering your personal `user.name` or `user.email`:

- `core.autocrlf = false` and `core.eol = lf` (paired with `.gitattributes`)
- `core.safecrlf = warn` and `core.longpaths = true`
- `core.hooksPath = .githooks`

If you want a machine-local safety guard enforcing a specific email for commits in this clone, set it in your local Git config (never committed):

```sh
git config --local user.email "you@example.com"
git config --local open592.requiredEmail "you@example.com"
```

## Git Hooks

Two repository hooks live in `.githooks/` and execute via native Node 26 TypeScript:

1. **`commit-msg` (`scripts/git-commit-msg.ts`):** Verifies a non-empty subject line, rejects disallowed attribution trailers, confirms an author email is configured, and checks `open592.requiredEmail` when locally set.
2. **`pre-commit` (`scripts/git-pre-commit.ts`):** Runs formatting verification, all linters, comment policy checks, and TypeScript typechecking before allowing a commit.

## Next Steps

See [Build System](/engineering/build-system/) for daily workspace commands (`just server`, `just client-run`, `just check`) and [Monorepo Architecture](/architecture/monorepo/) for package and service boundaries.
