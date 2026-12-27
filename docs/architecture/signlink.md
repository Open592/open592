---
title: SignLink Architecture
description: Isolated platform service worker, two-tier class-loader ABI boundary, bounded cache storage, and JDK 27 native loading modernization.
---

## Role & Two-Tier Class Loading

In original revision 592 browser applets, a signed loader jar held privileged OS access while the game client ran untrusted; the client delegated every socket, file, thread, display-mode, and native-library call to `SignLink` injected via `client.providesignlink(signLink)`.

Open592 preserves this exact two-tier isolation on JDK 27 inside `PipelineRunner` (see [Client Pipeline Architecture](/architecture/client-pipeline/) and [Networking Architecture](/architecture/networking/)):

```mermaid
flowchart TD
  AppCL["Application ClassLoader (open592 runtime)"] --> SignCL["signlinkLoader (signlink-recompiled.jar)"]
  AppCL --> ClientCL["IsolatedClientClassLoader (client-recompiled.jar)"]

  SignCL --> Shared["Shared ABI (5 classes): SignLink, SignLinkTask, BufferedFile, MonotonicClock, AudioPlayer"]
  SignCL --> Private["Loader-Private (2 classes): SignLinkCursorHelper (f), SignLinkDisplayMode (g)"]

  ClientCL -.->|"Delegated ONLY for 5 ABI types"| Shared
  ClientCL --> ClientCode["537 Client Classes (isolated client!f & client!g)"]
  ClientCL --> Bridge["ClassLoaderNativeBridge (defined via defineClass -> System.load)"]
  Bridge --> Natives["jaggl, jagmisc, sw3d bound to ClientCL"]
```

- **Why selective delegation matters:** Both `loader` and `client` define unrelated obfuscated classes named `f` and `g`. Delegating only the 5 shared ABI types (`et`, `of`, `qn`, `qt`, `rp` — or their mapped names) lets `client` call `SignLink` without colliding with `loader!f` (`SignLinkCursorHelper`) or `loader!g` (`SignLinkDisplayMode`).
- **Same-loader JNI binding:** `IsolatedClientClassLoader` defines `ClassLoaderNativeBridge` directly inside itself so `NativeLibraryResolver` loads `jaggl`, `jagmisc`, and `sw3d` into the client class loader—the exact loader defining the JNI classes—with zero `--add-opens` flags.

## The Seven SignLink Classes

| Mapped Name            | 592 Name   | Scope       | Responsibility                                                                                    |
| ---------------------- | ---------- | ----------- | ------------------------------------------------------------------------------------------------- |
| `SignLink`             | `et`       | Shared ABI  | Priority-10 daemon worker thread servicing OS, I/O, socket, thread, and native requests           |
| `SignLinkTask`         | `qt`       | Shared ABI  | Request handle (`c` opcode, `a`/`d`/`e` inputs, `volatile f` status `0/1/2`, `volatile b` result) |
| `BufferedFile`         | `rp`       | Shared ABI  | Capacity-capped `RandomAccessFile` wrapper backing cache files and preferences                    |
| `MonotonicClock`       | `of`       | Shared ABI  | Synchronized millisecond clock compensating backward wall-clock jumps                             |
| `AudioPlayer`          | `qn`       | Shared ABI  | PCM audio output interface implemented by Java Sound mixer adapters                               |
| `SignLinkCursorHelper` | `loader!f` | Loader-only | `java.awt.Robot` pointer warping and custom `BufferedImage` hardware cursors                      |
| `SignLinkDisplayMode`  | `loader!g` | Loader-only | `GraphicsDevice` exclusive fullscreen mode enumeration and switching                              |

## Asynchronous Worker Queue

Client threads never perform privileged I/O inline; they enqueue a `SignLinkTask` onto `SignLink`'s synchronized FIFO list and either poll `task.f` or block on `task.wait()` (opcode `21`):

```mermaid
sequenceDiagram
  participant Caller as Client Thread
  participant SL as SignLink Daemon (Priority 10)
  Caller->>SL: enqueue(SignLinkTask{opcode, args, f=0}) + notify()
  SL->>SL: Dequeue task & execute OS/JVM operation
  alt Success
    SL-->>Caller: task.b = result, task.f = 1, task.notify()
  else Throwable
    SL-->>Caller: task.f = 2, task.notify()
  end
```

| Opcodes          | Category    | Operation                                                                                           |
| ---------------- | ----------- | --------------------------------------------------------------------------------------------------- |
| `1`, `4`         | Networking  | Open TCP `Socket(host, port)` (`1`) or HTTP `URL.openStream()` (`4`), subject to 5 s error cooldown |
| `3`, `21`        | DNS         | Reverse IP hostname lookup (`3`) and synchronous forward `InetAddress` lookup (`21`)                |
| `2`              | Threading   | Spawn daemon `Thread(Runnable)` at requested priority (used by `BufferedSocket` and `Js5DiskCache`) |
| `5`, `6`, `7`    | Fullscreen  | Enumerate `DisplayMode[]` (`5`), enter exclusive fullscreen (`6`), restore desktop mode (`7`)       |
| `8`, `9`         | Reflection  | `Class.getDeclaredMethod` (`8`) and `getDeclaredField` (`9`) for `ReflectionCheck`                  |
| `12`             | Preferences | Open 10 KB bounded preferences `BufferedFile` (`jagex_<game>_preferences*.dat`)                     |
| `14`, `15`, `17` | Cursor      | `Robot.mouseMove` (`14`), toggle 1×1 blank cursor (`15`), install ARGB custom cursor (`17`)         |
| `16`, `18`, `19` | Desktop     | Launch external URL (`16`), read/write system clipboard (`18`/`19`)                                 |
| `11`, `20`       | Natives     | Unload client libraries (`11`) and load `jagmisc` (`20`) — modernized by `NativeLibraryResolver`    |

## Bounded Cache Files & JDK 27 Modernization

- **Cache initialization:** `new SignLink(applet, 32 + modeWhat, "runescape", 30)` locates `~/.jagex_cache_<storeId>/` (falling back across platform search directories) and opens bounded `BufferedFile` handles:
  - `random.dat` (`25 B` cap) — 24-byte client UID seed (`SignLink.n`)
  - `main_file_cache.dat2` (`200 MiB` cap) — shared 520-byte-sector JS5 store (`SignLink.v`)
  - `main_file_cache.idx255` (`1 MiB` cap) — archive reference tables (`SignLink.a`)
  - `main_file_cache.idx0..29` (`1 MiB` cap each) — per-archive index tables (`SignLink.i[]`)
  - `SignLink.b()` signals shutdown, joins the worker thread, and flushes/closes every open `BufferedFile`.
- **Removed legacy JDK internals (`platform.native-resolution`):** `NativeLoaderPatchTransformer` rewrites four 2010-era reflection hacks inside SignLink at Stage 3:
  1. **`sw3d` loader (`SignLink.a(Class, int)`):** Replaces private `Runtime.load0` reflection with `NativeLibraryResolver.loadSw3d()`.
  2. **`jagmisc` loader (opcode `20`):** Replaces legacy DLL extraction with `NativeLibraryResolver.loadJagmisc()`.
  3. **Library unload (opcode `11`):** Replaces private `ClassLoader.nativeLibraries` reflection with `NativeLibraryResolver.unloadClientLibraries()` (safe no-op managed by the JVM).
  4. **Fullscreen helper (`SignLinkDisplayMode`):** Strips private `sun.awt.Win32GraphicsDevice.valid` reflection in favor of public `GraphicsDevice.setFullScreenWindow`.
