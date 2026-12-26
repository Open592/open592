import type { Logger } from "@open592/logging";
import { PacketBuffer } from "@open592/protocol";
import type { IsaacCipher, ServerPacket } from "@open592/protocol";

import {
  DEFAULT_ACTIVE_TAB,
  GAMEFRAME_INTERFACES,
  LOGIN_CLIENTSCRIPTS,
  panelHideRulesForStyle,
  rootInterfaceForStyle,
  subInterfacesForStyle,
  VARC_SELECTED_TAB,
  VARP_RUN_MODE,
  WORLD_MAP_SCRIPT_ARGS,
} from "./gameframe.ts";
import type { FrameStyle } from "./gameframe.ts";
import {
  buildIfCloseSub,
  buildIfOpenSub,
  buildIfOpenTop,
  buildIfSetHide,
  buildMessageGame,
  buildMinimapFlag,
  buildRunClientScript,
  buildToplevelVarTransmit,
  buildUpdateRunEnergy,
  buildUpdateRunWeight,
  buildUpdateStat,
  buildVarbit,
  buildVarc,
  buildVarp,
  SUB_INTERFACE_TYPE,
} from "./packets.ts";
import type { TilePoint } from "./pathfinder.ts";
import type { PlayerProfile } from "./playerProfile.ts";
import type { Scene } from "./scene.ts";
import type { WorldState } from "./worldState.ts";

/** Sink callback delivering framed outbound bytes to a connected client socket. */
export type PacketWriter = (data: Uint8Array) => void;

/** Construction options for an active revision-592 in-game {@link GameSession}. */
export interface GameSessionOptions {
  /** Assigned GPI player slot (1..2047). */
  readonly playerIndex: number;
  /** Loaded player account state and spawn coordinates. */
  readonly profile: PlayerProfile;
  /** Scene build-area tracker and collision source. */
  readonly scene: Scene;
  /** Outbound server-to-client ISAAC cipher (+50 seed). */
  readonly encodeCipher: IsaacCipher;
  /** Inbound client-to-server ISAAC cipher. */
  readonly decodeCipher: IsaacCipher;
  /** Gameframe matching the display mode reported at login. */
  readonly frameStyle: FrameStyle;
  /** Outbound transport writer. */
  readonly write: PacketWriter;
  /** Callback invoked when the session logs out or hits an unrecoverable protocol error. */
  readonly close: () => void;
  /** Structured session logger. */
  readonly logger: Logger;
  /** Optional Coordinator fencing lease epoch for checkpointing and release. */
  readonly leaseEpoch?: number;
  /** Optional initial save sequence counter loaded from storage. */
  readonly initialSaveSeq?: number;
  /** Whether the hosting world is a members world (loginok byte 9). */
  readonly isMembersWorld?: boolean;
  /** Optional async logout hook flushed before transmitting {@code LOGOUT (33)}. */
  readonly onRequestLogout?: () => void;
  /** Optional owning {@link WorldState} providing shared dev command registry and telemetry. */
  readonly world?: WorldState;
  /** Optional callback handling decoded {@code CLIENT_CHEAT (78)} commands (overrides world registry when provided). */
  readonly onClientCheat?: (rawBody: Uint8Array) => void;
}

/** Parsed coordinates and run flag from a client-to-server scenery interaction packet. */
export interface ParsedLocOp {
  /** Absolute X coordinate of the clicked scenery object. */
  readonly x: number;
  /** Absolute Z coordinate of the clicked scenery object. */
  readonly z: number;
  /** Archive 16 location definition id. */
  readonly locId: number;
  /** Whether the Ctrl-run modifier was held at click time. */
  readonly run: boolean;
}

/** Decodes any of the five revision-592 scenery interaction packets (opcodes 77, 14, 10, 67, 11). */
export function parseLocOpPacket(opcode: number, body: Uint8Array): ParsedLocOp {
  const buf = new PacketBuffer(body);
  if (opcode === 77) {
    const x = buf.g2Alt3();
    const run = buf.g1() === 1;
    const locId = buf.g2();
    const z = buf.g2();
    return { x, z, locId, run };
  }
  if (opcode === 14) {
    const x = buf.g2Alt2();
    const z = buf.g2Alt2();
    const locId = buf.g2Alt3();
    const run = buf.g1() === 1;
    return { x, z, locId, run };
  }
  if (opcode === 10) {
    const x = buf.g2Alt1();
    const run = buf.g1() === 1;
    const z = buf.g2();
    const locId = buf.g2Alt3();
    return { x, z, locId, run };
  }
  if (opcode === 67) {
    const z = buf.g2Alt3();
    const locId = buf.g2Alt2();
    const x = buf.g2Alt3();
    const run = buf.g1Alt2() === 1;
    return { x, z, locId, run };
  }
  const run = buf.g1() === 1;
  const z = buf.g2Alt1();
  const locId = buf.g2Alt2();
  const x = buf.g2();
  return { x, z, locId, run };
}

/** Builds the complete {@code IF_OPENTOP} + {@code IF_OPENSUB} + CS2 reconciliation batch for {@code style}. */
export function buildGameframePackets(
  style: FrameStyle,
  mode: number,
  nextSequence: () => number,
): ServerPacket[] {
  const batch: ServerPacket[] = [
    buildIfOpenTop(rootInterfaceForStyle(style), mode, nextSequence()),
  ];
  for (const sub of subInterfacesForStyle(style)) {
    batch.push(buildIfOpenSub(sub.parent, sub.component, sub.interfaceId, 1, nextSequence()));
  }
  for (const script of LOGIN_CLIENTSCRIPTS) {
    batch.push(buildRunClientScript(script.scriptId, script.args, nextSequence()));
  }
  batch.push(buildVarc(VARC_SELECTED_TAB, DEFAULT_ACTIVE_TAB));
  for (const hide of panelHideRulesForStyle(style)) {
    batch.push(buildIfSetHide(hide.interfaceId, hide.component, hide.hidden, nextSequence()));
  }
  batch.push(buildToplevelVarTransmit());
  return batch;
}

/** Builds initial skill, run energy, weight, varp/varbit, and optional welcome chat packets. */
export function buildPlayerStatePackets(
  profile: Pick<
    PlayerProfile,
    "skills" | "runEnergy" | "weight" | "varps" | "varbits" | "welcomeMessages"
  >,
  runMode: boolean,
  includeMessages: boolean,
): ServerPacket[] {
  const batch: ServerPacket[] = profile.skills.map((skill) =>
    buildUpdateStat(skill.id, skill.level, skill.experience),
  );
  batch.push(buildUpdateRunEnergy(profile.runEnergy), buildUpdateRunWeight(profile.weight));

  const varpEntries: [number, number][] = [
    ...profile.varps.entries(),
    [VARP_RUN_MODE, runMode ? 1 : 0],
  ];
  const varps = new Map<number, number>(varpEntries);
  for (const [varpId, value] of varps) {
    batch.push(buildVarp(varpId, value));
  }
  for (const [varbitId, value] of profile.varbits) {
    batch.push(buildVarbit(varbitId, value));
  }
  if (includeMessages) {
    for (const text of profile.welcomeMessages) {
      batch.push(buildMessageGame(text));
    }
  }
  return batch;
}

/** Outcome of evaluating an interface button click on an active gameframe. */
export type ButtonActionResult =
  | { readonly kind: "none" }
  | { readonly kind: "toggle_run" }
  | { readonly kind: "restore_frame" }
  | { readonly kind: "logout" }
  | { readonly kind: "packets"; readonly packets: readonly ServerPacket[] };

/** Resolves built-in 592 gameframe button actions (logout, run orb, graphics settings, world map). */
export function resolveGameframeButtonAction(
  interfaceId: number,
  componentId: number,
  op: number,
  frameStyle: FrameStyle,
  playerCoord: number,
  nextSequence: () => number,
): ButtonActionResult {
  if (op !== 1) {
    return { kind: "none" };
  }
  if (interfaceId === GAMEFRAME_INTERFACES.LOGOUT && componentId === 6) {
    return { kind: "logout" };
  }
  if (interfaceId === 750 && componentId === 1) {
    return { kind: "toggle_run" };
  }
  if (interfaceId === 261 && (componentId === 16 || componentId === 18)) {
    const slot = frameStyle === "fixed" ? 16 : 8;
    const modalId =
      componentId === 16
        ? GAMEFRAME_INTERFACES.GRAPHICS_OPTIONS
        : GAMEFRAME_INTERFACES.AUDIO_OPTIONS;
    return {
      kind: "packets",
      packets: [
        buildIfOpenSub(
          rootInterfaceForStyle(frameStyle),
          slot,
          modalId,
          SUB_INTERFACE_TYPE.MODAL,
          nextSequence(),
        ),
      ],
    };
  }
  if (
    (interfaceId === GAMEFRAME_INTERFACES.GRAPHICS_OPTIONS && componentId === 49) ||
    (interfaceId === GAMEFRAME_INTERFACES.AUDIO_OPTIONS && componentId === 20)
  ) {
    const slot = frameStyle === "fixed" ? 16 : 8;
    return {
      kind: "packets",
      packets: [buildIfCloseSub(rootInterfaceForStyle(frameStyle), slot, nextSequence())],
    };
  }
  if (
    (interfaceId === GAMEFRAME_INTERFACES.FIXED && componentId === 130) ||
    (interfaceId === GAMEFRAME_INTERFACES.RESIZABLE && componentId === 174)
  ) {
    return {
      kind: "packets",
      packets: [
        buildIfOpenTop(GAMEFRAME_INTERFACES.WORLD_MAP, 0, nextSequence()),
        buildVarc(622, playerCoord),
        buildVarc(674, playerCoord),
        buildRunClientScript(1369, WORLD_MAP_SCRIPT_ARGS, nextSequence()),
      ],
    };
  }
  if (interfaceId === GAMEFRAME_INTERFACES.WORLD_MAP && componentId === 47) {
    return { kind: "restore_frame" };
  }
  return { kind: "none" };
}

/** Parsed display-mode payload from inbound {@code WINDOW_STATUS} (opcode 58). */
export interface ParsedWindowStatus {
  /** Client display mode byte (1 fixed, 2 resizable, 3 fullscreen). */
  readonly displayMode: number;
  /** Client viewport width in pixels. */
  readonly width: number;
  /** Client viewport height in pixels. */
  readonly height: number;
}

/** Decodes an inbound {@code WINDOW_STATUS} (opcode 58) body. */
export function parseWindowStatusPacket(body: Uint8Array): ParsedWindowStatus {
  const buf = new PacketBuffer(body);
  const displayMode = buf.g1();
  const width = buf.g2();
  const height = buf.g2();
  buf.g1();
  return { displayMode, width, height };
}

/** Packs {@code (plane, x, z)} into the 30-bit coordinate integer expected by CS2 world-map varcs. */
export function packPlayerCoord(plane: number, x: number, z: number): number {
  return ((plane & 0x3) << 28) | ((x & 0x3fff) << 14) | (z & 0x3fff);
}

/** Builds a {@code MINIMAP_FLAG} packet rebased to the active scene origin, or clears if absent or out of bounds. */
export function buildMinimapFlagForScene(
  scene: Pick<Scene, "baseX" | "baseZ" | "buildSize">,
  destination: TilePoint | undefined,
): ServerPacket {
  if (destination === undefined) {
    return buildMinimapFlag();
  }
  const localX = destination.x - scene.baseX;
  const localZ = destination.z - scene.baseZ;
  if (localX >= 0 && localX < scene.buildSize && localZ >= 0 && localZ < scene.buildSize) {
    return buildMinimapFlag(localX, localZ);
  }
  return buildMinimapFlag();
}
