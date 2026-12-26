import { Player } from "@open592/engine";
import {
  SERVER_OPCODES,
  concatBytes,
  createPlayerPrivileges,
  frameServerPacket,
} from "@open592/protocol";
import type { ClientCheatPacket, IsaacCipher, ServerPacket } from "@open592/protocol";

import { encodePlayerEffects } from "./effectEncoder.ts";
import { VARP_RUN_MODE } from "./gameframe.ts";
import type { FrameStyle } from "./gameframe.ts";
import {
  buildGameframePackets,
  buildMinimapFlagForScene,
  buildPlayerStatePackets,
} from "./gameSessionHelpers.ts";
import type { GameSessionOptions } from "./gameSessionHelpers.ts";
import type { PlayerInfoEncoder } from "./gpi.ts";
import { buildLoginInfoBlock, buildMinimapFlag, buildPlayerInfo } from "./packets.ts";
import { dispatchSessionInboundPacket } from "./sessionInbound.ts";
import { buildLoginInfoOptions } from "./sessionSnapshot.ts";
import type { TeleportController } from "./teleport.ts";

/** Internal dependencies passed from {@link GameSession} to its login, inbound, and tick helpers. */
export interface SessionRuntimeBridge {
  /** Session configuration options. */
  readonly options: GameSessionOptions;
  /** Unified domain player entity. */
  readonly player: Player;
  /** Active GPI encoder. */
  readonly gpi: PlayerInfoEncoder;
  /** Transitional multi-tick teleport controller. */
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

/** Constructs the domain {@link Player} backing a {@link GameSession} from {@code options}. */
export function createSessionPlayer(options: GameSessionOptions): Player {
  return new Player({
    index: options.playerIndex,
    username: options.profile.username,
    ...(options.profile.accountId === undefined ? {} : { accountId: options.profile.accountId }),
    coord: {
      x: options.profile.spawnX,
      z: options.profile.spawnZ,
      plane: options.profile.spawnPlane,
    },
    appearance: options.profile.appearance,
    privileges: createPlayerPrivileges(options.profile.rights, options.profile.playerModLevel ?? 0),
    initialState: {
      skills: options.profile.skills,
      varps: options.profile.varps,
      varbits: options.profile.varbits,
      runEnergy: options.profile.runEnergy,
      weight: options.profile.weight,
    },
    ...(options.world === undefined ? {} : { symbols: options.world.engine.symbols }),
  });
}

/** Encodes and transmits any queued {@link PlayerEffect}s accumulated on {@code bridge.player}. */
export function flushSessionEffects(bridge: SessionRuntimeBridge): void {
  if (bridge.isClosed()) {
    return;
  }
  const effects = bridge.player.drainEffects();
  if (effects.length === 0) {
    return;
  }
  const packets = encodePlayerEffects(effects, {
    frameStyle: bridge.getFrameStyle(),
    scene: bridge.options.scene,
    nextSequence: () => bridge.nextSequence(),
    rebuildScene: () => bridge.rebuildScene(),
  });
  bridge.sendPackets(packets);
}

/** Sends gameframe layout and live player state packets for login or resize reconciliation. */
export function sendSessionFrameAndState(
  bridge: SessionRuntimeBridge,
  mode: number,
  includeMessages: boolean,
): void {
  const { player } = bridge;
  bridge.sendPackets([
    ...buildGameframePackets(bridge.getFrameStyle(), mode, () => bridge.nextSequence()),
    ...buildPlayerStatePackets(
      {
        skills: player.state.skills,
        runEnergy: player.state.runEnergy,
        weight: player.state.weight,
        varps: player.state.varps,
        varbits: player.state.varbits,
        welcomeMessages: bridge.options.profile.welcomeMessages,
      },
      player.movement.runMode,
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
  bridge.sendPackets([buildPlayerInfo(bridge.gpi.buildTick(true))]);
  bridge.options.logger.info("session.entered_world", "Player entered Lumbridge world.", {
    username: profile.username,
    player_index: bridge.player.index,
    x: bridge.player.x,
    z: bridge.player.z,
    plane: bridge.player.plane,
    frame_style: bridge.getFrameStyle(),
  });
}

/** Routes a single framed inbound client packet through {@link dispatchSessionInboundPacket} and flushes effects. */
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
      const dest = bridge.player.movement.routeTo(
        bridge.player,
        scene.clip,
        targetX,
        targetZ,
        ctrlRun,
      );
      bridge.sendPackets([buildMinimapFlagForScene(scene, dest)]);
    },
    logout: () => {
      bridge.logout();
    },
    toggleRun: () => {
      bridge.player.setVarp(VARP_RUN_MODE, bridge.player.movement.toggleRunMode() ? 1 : 0);
    },
    sendMany: (packets) => {
      bridge.sendPackets(packets);
    },
    restoreFrame: () => {
      const batch: ServerPacket[] = [bridge.rebuildScene()];
      if (bridge.player.movement.destination !== undefined) {
        batch.push(buildMinimapFlagForScene(scene, bridge.player.movement.destination));
      }
      bridge.sendPackets(batch);
      bridge.player.pendingAppearance = true;
      sendSessionFrameAndState(bridge, 2, false);
    },
    handleClientCheat: (packet, rawBody) => {
      bridge.handleCheat(packet, rawBody);
    },
  });
  flushSessionEffects(bridge);
}

/** Phase 2 action tick: advances active teleport state and returns true if movement must remain locked. */
export function runSessionActionTick(bridge: SessionRuntimeBridge): boolean {
  if (bridge.isClosed()) {
    return true;
  }
  const teleOutcome = bridge.teleport.tick(bridge.player);
  return bridge.teleport.isLocked || teleOutcome.transferred;
}

/** Phase 4 sync tick: checks scene rebuilds, flushes queued effects, and emits {@code PLAYER_INFO}. */
export function syncSessionTick(
  bridge: SessionRuntimeBridge,
  clearMinimapFlag: boolean,
  clearGpiAfterBuild: boolean,
): void {
  if (bridge.isClosed()) {
    return;
  }
  const { scene } = bridge.options;
  const { player } = bridge;
  const packets: ServerPacket[] = [];
  const rebuilt = scene.needsRebuild(player.x, player.z, player.plane);
  if (rebuilt) {
    packets.push(bridge.rebuildScene());
  }
  const effects = player.drainEffects();
  if (effects.length > 0) {
    packets.push(
      ...encodePlayerEffects(effects, {
        frameStyle: bridge.getFrameStyle(),
        scene,
        nextSequence: () => bridge.nextSequence(),
        rebuildScene: () => bridge.rebuildScene(),
      }),
    );
  }
  if (clearMinimapFlag) {
    packets.push(buildMinimapFlag());
  } else if (rebuilt && player.movement.destination !== undefined) {
    packets.push(buildMinimapFlagForScene(scene, player.movement.destination));
  }
  packets.push(buildPlayerInfo(bridge.gpi.buildTick(clearGpiAfterBuild)));
  bridge.sendPackets(packets);
}
