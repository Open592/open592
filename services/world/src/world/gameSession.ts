import { SERVER_OPCODES, concatBytes, frameServerPacket } from "@open592/protocol";
import type { PlayerSnapshot, ServerPacket } from "@open592/protocol";

import { VARP_RUN_MODE } from "./gameframe.ts";
import type { FrameStyle } from "./gameframe.ts";
import {
  buildGameframePackets,
  buildMinimapFlagForScene,
  buildPlayerStatePackets,
} from "./gameSessionHelpers.ts";
import type { GameSessionOptions } from "./gameSessionHelpers.ts";
import { PlayerInfoEncoder } from "./gpi.ts";
import { InboundPacketReader } from "./inboundReader.ts";
import { MovementQueue } from "./movementQueue.ts";
import {
  buildLoginInfoBlock,
  buildLogout,
  buildMinimapFlag,
  buildPlayerInfo,
  buildUpdateRebootTimer,
  buildVarp,
} from "./packets.ts";
import { PlayerEntity } from "./playerAppearance.ts";
import { dispatchSessionInboundPacket } from "./sessionInbound.ts";
import { buildLoginInfoOptions, buildPlayerSnapshot } from "./sessionSnapshot.ts";

export type { GameSessionOptions, PacketWriter } from "./gameSessionHelpers.ts";

/** Active in-game revision-592 player session handling login burst, movement, and GPI ticks. */
export class GameSession {
  readonly #options: GameSessionOptions;
  readonly #inbound: InboundPacketReader;
  #frameStyle: FrameStyle;
  readonly #gpi: PlayerInfoEncoder;
  readonly #player: PlayerEntity;
  readonly #movement: MovementQueue;
  #saveSeq: number;
  #sequence = 0;
  #closed = false;

  /** Initializes a logged-in player session before sending the login burst. */
  constructor(options: GameSessionOptions) {
    this.#options = options;
    this.#inbound = new InboundPacketReader(options.decodeCipher);
    this.#frameStyle = options.frameStyle;
    this.#saveSeq = options.initialSaveSeq ?? 0;
    this.#gpi = new PlayerInfoEncoder(options.playerIndex);
    this.#player = new PlayerEntity(
      options.playerIndex,
      options.profile.spawnX,
      options.profile.spawnZ,
      options.profile.spawnPlane,
      options.profile.appearance,
    );
    this.#gpi.addPlayer(this.#player);
    this.#movement = new MovementQueue((options.profile.varps.get(VARP_RUN_MODE) ?? 0) !== 0);
  }

  /** Optional persistent Coordinator account UUIDv7. */
  get accountId(): string | undefined {
    return this.#options.profile.accountId;
  }

  /** Fencing lease epoch issued by the Coordinator (0 when running unleased in unit tests). */
  get leaseEpoch(): number {
    return this.#options.leaseEpoch ?? 0;
  }

  /** Player slot index assigned to this session (1..2047). */
  get playerIndex(): number {
    return this.#player.index;
  }

  /** Advances and returns the next per-account save sequence number. */
  nextSaveSeq(): number {
    this.#saveSeq += 1;
    return this.#saveSeq;
  }

  /** Captures an immutable {@link PlayerSnapshot} of this player's live world state for checkpointing. */
  captureSnapshot(): PlayerSnapshot {
    return buildPlayerSnapshot(this.#player, this.#options.profile, this.#movement.runMode);
  }

  /** Current absolute player X coordinate. */
  get x(): number {
    return this.#player.x;
  }

  /** Current absolute player Z coordinate. */
  get z(): number {
    return this.#player.z;
  }

  /** Current player plane (0..3). */
  get plane(): number {
    return this.#player.plane;
  }

  /** Sends the 10 inline info bytes, login world packet, gameframe, player state, and initial GPI. */
  sendLoginBurst(): void {
    const { profile } = this.#options;
    const isMembersWorld = this.#options.isMembersWorld ?? profile.member;
    const info = buildLoginInfoBlock(
      this.#player.index,
      profile.member,
      profile.rights,
      buildLoginInfoOptions(profile, isMembersWorld),
    );
    const gpiInit = this.#gpi.buildLoginBlock();
    const rebuild = this.#rebuildScene();

    const worldPacket = frameServerPacket(
      { opcode: SERVER_OPCODES.REBUILD_NORMAL, body: concatBytes([gpiInit, rebuild.body]) },
      this.#options.encodeCipher,
    );
    this.#options.write(concatBytes([info, worldPacket]));

    this.#sendFrameAndState(0, true);
    this.#player.pendingAppearance = true;
    this.#sendPacket(buildPlayerInfo(this.#gpi.buildTick()));

    this.#options.logger.info("session.entered_world", "Player entered Lumbridge world.", {
      username: profile.username,
      player_index: this.#player.index,
      x: this.#player.x,
      z: this.#player.z,
      plane: this.#player.plane,
      frame_style: this.#frameStyle,
    });
  }

  /** Feeds raw incoming client TCP bytes into the ISAAC packet framer and dispatches handlers. */
  handleData(chunk: Uint8Array): void {
    if (this.#closed) {
      return;
    }
    try {
      for (const packet of this.#inbound.feed(chunk)) {
        this.#dispatchInbound(packet.opcode, packet.body);
      }
    } catch (error) {
      this.#options.logger.warn(
        "session.protocol_error",
        "Closing session after inbound decode error.",
        {},
        error,
      );
      this.markClosed();
      this.#options.close();
    }
  }

  /** Advances movement, rebuilds the scene if near the build-area edge, and emits {@code PLAYER_INFO}. */
  tick(): void {
    if (this.#closed) {
      return;
    }
    const { scene } = this.#options;
    const outcome = this.#movement.stepTick(this.#player, scene.clip);
    const packets: ServerPacket[] = [];
    const rebuilt = scene.needsRebuild(this.#player.x, this.#player.z, this.#player.plane);
    if (rebuilt) {
      packets.push(this.#rebuildScene());
    }
    if (outcome.clearMinimapFlag) {
      packets.push(buildMinimapFlag());
    } else if (rebuilt && this.#movement.destination !== undefined) {
      packets.push(buildMinimapFlagForScene(scene, this.#movement.destination));
    }
    packets.push(buildPlayerInfo(this.#gpi.buildTick()));
    this.#sendMany(packets);
  }

  /** Transmits {@code UPDATE_REBOOT_TIMER} (opcode 92) with remaining 600ms ticks. */
  sendRebootTimer(ticks: number): void {
    if (this.#closed) {
      return;
    }
    this.#sendPacket(buildUpdateRebootTimer(ticks));
  }

  /** Sends {@code LOGOUT} (opcode 33), marks the session closed, and terminates the connection. */
  logout(): void {
    if (this.#closed) {
      return;
    }
    if (this.#options.onRequestLogout === undefined) {
      this.forceDisconnect(true);
      return;
    }
    this.#options.onRequestLogout();
  }

  /** Disconnects the player, optionally sending {@code LOGOUT (33)} before closing the transport. */
  forceDisconnect(sendLogoutPacket: boolean): void {
    if (this.#closed) {
      return;
    }
    if (sendLogoutPacket) {
      this.#sendPacket(buildLogout());
    }
    this.#options.logger.info("session.logout", "Player logged out.", {
      username: this.#options.profile.username,
      player_index: this.#player.index,
    });
    this.markClosed();
    this.#options.close();
  }

  /** Marks this session closed so further ticks or socket callbacks become no-ops. */
  markClosed(): void {
    this.#closed = true;
  }

  #nextSequence(): number {
    this.#sequence = (this.#sequence + 1) & 0xffff;
    return this.#sequence;
  }

  #sendPacket(packet: ServerPacket): void {
    this.#options.write(frameServerPacket(packet, this.#options.encodeCipher));
  }

  #sendMany(packets: readonly ServerPacket[]): void {
    if (packets.length > 0) {
      this.#options.write(
        concatBytes(packets.map((p) => frameServerPacket(p, this.#options.encodeCipher))),
      );
    }
  }

  #sendFrameAndState(mode: number, includeMessages: boolean): void {
    this.#sendMany([
      ...buildGameframePackets(this.#frameStyle, mode, () => this.#nextSequence()),
      ...buildPlayerStatePackets(this.#options.profile, this.#movement.runMode, includeMessages),
    ]);
  }

  #rebuildScene(): ServerPacket {
    const { scene } = this.#options;
    const rebuild = scene.rebuild(this.#player.x, this.#player.z, this.#player.plane, true);
    this.#gpi.rebase(scene.baseX, scene.baseZ);
    return rebuild;
  }

  #dispatchInbound(opcode: number, body: Uint8Array): void {
    if (this.#closed) {
      return;
    }
    const { scene } = this.#options;
    dispatchSessionInboundPacket(opcode, body, {
      player: this.#player,
      frameStyle: this.#frameStyle,
      nextSequence: () => this.#nextSequence(),
      switchFrameStyle: (nextStyle, displayMode, width, height) => {
        this.#frameStyle = nextStyle;
        this.#sendFrameAndState(2, false);
        this.#options.logger.info("session.frame_switched", "Switched active gameframe style.", {
          display_mode: displayMode,
          frame_style: this.#frameStyle,
          width,
          height,
        });
      },
      routeTo: (targetX, targetZ, ctrlRun) => {
        const dest = this.#movement.routeTo(this.#player, scene.clip, targetX, targetZ, ctrlRun);
        this.#sendPacket(buildMinimapFlagForScene(scene, dest));
      },
      logout: () => {
        this.logout();
      },
      toggleRun: () => {
        this.#sendPacket(buildVarp(VARP_RUN_MODE, this.#movement.toggleRunMode() ? 1 : 0));
      },
      sendMany: (packets) => {
        this.#sendMany(packets);
      },
      restoreFrame: () => {
        const batch: ServerPacket[] = [this.#rebuildScene()];
        if (this.#movement.destination !== undefined) {
          batch.push(buildMinimapFlagForScene(scene, this.#movement.destination));
        }
        this.#sendMany(batch);
        this.#player.pendingAppearance = true;
        this.#sendFrameAndState(2, false);
      },
    });
  }
}
