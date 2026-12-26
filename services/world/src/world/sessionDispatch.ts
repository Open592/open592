import { SERVER_OPCODES, concatBytes, frameServerPacket } from "@open592/protocol";
import type { ClientCheatPacket, IsaacCipher, ServerPacket } from "@open592/protocol";

import { VARP_RUN_MODE } from "./gameframe.ts";
import type { FrameStyle } from "./gameframe.ts";
import {
  buildGameframePackets,
  buildMinimapFlagForScene,
  buildPlayerStatePackets,
} from "./gameSessionHelpers.ts";
import type { GameSessionOptions } from "./gameSessionHelpers.ts";
import type { PlayerInfoEncoder } from "./gpi.ts";
import type { MovementQueue } from "./movementQueue.ts";
import { buildLoginInfoBlock, buildMinimapFlag, buildPlayerInfo } from "./packets.ts";
import type { PlayerEntity } from "./playerAppearance.ts";
import { dispatchSessionInboundPacket } from "./sessionInbound.ts";
import { buildLoginInfoOptions } from "./sessionSnapshot.ts";
import type { LivePlayerState } from "./sessionState.ts";
import type { TeleportController } from "./teleport.ts";

/** Internal dependencies passed from {@link GameSession} to its login and inbound dispatch helpers. */
export interface SessionRuntimeBridge {
  /** Session configuration options. */
  readonly options: GameSessionOptions;
  /** Live player entity. */
  readonly player: PlayerEntity;
  /** Mutable player skills/vars state. */
  readonly state: LivePlayerState;
  /** Active GPI encoder. */
  readonly gpi: PlayerInfoEncoder;
  /** Movement queue controller. */
  readonly movement: MovementQueue;
  /** Teleport state machine controller. */
  readonly teleport: TeleportController;
  /** Returns active gameframe style. */
  getFrameStyle(): FrameStyle;
  /** Updates active gameframe style. */
  setFrameStyle(next: FrameStyle): void;
  /** Allocates next monotonic 16-bit sequence number. */
  nextSequence(): number;
  /** Sends framed server packets. */
  sendPackets(packets: readonly ServerPacket[]): void;
  /** Rebuilds active scene and rebases GPI. */
  rebuildScene(): ServerPacket;
  /** Initiates session logout. */
  logout(): void;
  /** Returns whether the session has already closed. */
  isClosed(): boolean;
  /** Dispatches a decoded {@code CLIENT_CHEAT} packet. */
  handleCheat(packet: ClientCheatPacket, rawBody: Uint8Array): void;
}

/** Sends gameframe layout and player state packets for login or resize reconciliation. */
export function sendSessionFrameAndState(
  bridge: SessionRuntimeBridge,
  mode: number,
  includeMessages: boolean,
): void {
  bridge.sendPackets([
    ...buildGameframePackets(bridge.getFrameStyle(), mode, () => bridge.nextSequence()),
    ...buildPlayerStatePackets(
      {
        skills: bridge.state.skills,
        runEnergy: bridge.state.runEnergy,
        weight: bridge.state.weight,
        varps: bridge.state.varps,
        varbits: bridge.state.varbits,
        welcomeMessages: bridge.options.profile.welcomeMessages,
      },
      bridge.movement.runMode,
      includeMessages,
    ),
  ]);
}

/** Transmits the 10 login info bytes, GPI-init world packet, gameframe, player state, and initial GPI tick. */
export function emitSessionLoginBurst(
  bridge: SessionRuntimeBridge,
  encodeCipher: IsaacCipher,
): void {
  const { profile } = bridge.options;
  const isMembersWorld = bridge.options.isMembersWorld ?? profile.member;
  const info = buildLoginInfoBlock(
    bridge.player.index,
    profile.member,
    profile.rights,
    buildLoginInfoOptions(profile, isMembersWorld),
  );
  const gpiInit = bridge.gpi.buildLoginBlock();
  const rebuild = bridge.rebuildScene();
  const worldPacket = frameServerPacket(
    { opcode: SERVER_OPCODES.REBUILD_NORMAL, body: concatBytes([gpiInit, rebuild.body]) },
    encodeCipher,
  );
  bridge.options.write(concatBytes([info, worldPacket]));
  sendSessionFrameAndState(bridge, 0, true);
  bridge.player.pendingAppearance = true;
  bridge.sendPackets([buildPlayerInfo(bridge.gpi.buildTick())]);
  bridge.options.logger.info("session.entered_world", "Player entered Lumbridge world.", {
    username: profile.username,
    player_index: bridge.player.index,
    x: bridge.player.x,
    z: bridge.player.z,
    plane: bridge.player.plane,
    frame_style: bridge.getFrameStyle(),
  });
}

/** Routes a single framed inbound client packet through {@link dispatchSessionInboundPacket}. */
export function dispatchSessionPacket(
  bridge: SessionRuntimeBridge,
  opcode: number,
  body: Uint8Array,
): void {
  if (bridge.isClosed()) {
    return;
  }
  const { scene } = bridge.options;
  dispatchSessionInboundPacket(opcode, body, {
    player: bridge.player,
    frameStyle: bridge.getFrameStyle(),
    nextSequence: () => bridge.nextSequence(),
    switchFrameStyle: (nextStyle, displayMode, width, height) => {
      bridge.setFrameStyle(nextStyle);
      sendSessionFrameAndState(bridge, 2, false);
      bridge.options.logger.info("session.frame_switched", "Switched active gameframe style.", {
        display_mode: displayMode,
        frame_style: nextStyle,
        width,
        height,
      });
    },
    routeTo: (targetX, targetZ, ctrlRun) => {
      if (bridge.teleport.isLocked) {
        return;
      }
      const dest = bridge.movement.routeTo(bridge.player, scene.clip, targetX, targetZ, ctrlRun);
      bridge.sendPackets([buildMinimapFlagForScene(scene, dest)]);
    },
    logout: () => {
      bridge.logout();
    },
    toggleRun: () => {
      bridge.sendPackets([
        bridge.state.setVarp(VARP_RUN_MODE, bridge.movement.toggleRunMode() ? 1 : 0),
      ]);
    },
    sendMany: (packets) => {
      bridge.sendPackets(packets);
    },
    restoreFrame: () => {
      const batch: ServerPacket[] = [bridge.rebuildScene()];
      if (bridge.movement.destination !== undefined) {
        batch.push(buildMinimapFlagForScene(scene, bridge.movement.destination));
      }
      bridge.sendPackets(batch);
      bridge.player.pendingAppearance = true;
      sendSessionFrameAndState(bridge, 2, false);
    },
    handleClientCheat: (packet, rawBody) => {
      bridge.handleCheat(packet, rawBody);
    },
  });
}

/** Advances teleportation, movement, scene rebuild checks, minimap flag, and GPI for one 600ms tick. */
export function advanceSessionTick(bridge: SessionRuntimeBridge): void {
  if (bridge.isClosed()) {
    return;
  }
  const { scene } = bridge.options;
  const teleOutcome = bridge.teleport.tick(bridge.player);
  const movementOutcome =
    bridge.teleport.isLocked || teleOutcome.transferred
      ? { clearMinimapFlag: false }
      : bridge.movement.stepTick(bridge.player, scene.clip);
  const packets: ServerPacket[] = [];
  const rebuilt = scene.needsRebuild(bridge.player.x, bridge.player.z, bridge.player.plane);
  if (rebuilt) {
    packets.push(bridge.rebuildScene());
  }
  if (movementOutcome.clearMinimapFlag) {
    packets.push(buildMinimapFlag());
  } else if (rebuilt && bridge.movement.destination !== undefined) {
    packets.push(buildMinimapFlagForScene(scene, bridge.movement.destination));
  }
  packets.push(buildPlayerInfo(bridge.gpi.buildTick()));
  bridge.sendPackets(packets);
}
