import type { Logger } from "@open592/logging";

import type { IsaacCipher } from "../engine/isaacCipher.ts";
import {
  CLIENT_OPCODES,
  IF_BUTTON_OPCODES,
  LOC_OP_OPCODES,
  SERVER_OPCODES,
} from "../engine/opcodes.ts";
import { PacketBuffer } from "../engine/packetBuffer.ts";
import { concatBytes, frameServerPacket } from "../engine/packetFraming.ts";
import type { ServerPacket } from "../engine/packetFraming.ts";
import { frameStyleFromDisplayMode, VARP_RUN_MODE } from "./gameframe.ts";
import type { FrameStyle } from "./gameframe.ts";
import {
  buildGameframePackets,
  buildMinimapFlagForScene,
  buildPlayerStatePackets,
  packPlayerCoord,
  parseLocOpPacket,
  parseWindowStatusPacket,
  resolveGameframeButtonAction,
} from "./gameSessionHelpers.ts";
import type { GameSessionOptions, PacketWriter } from "./gameSessionHelpers.ts";
import { PlayerInfoEncoder } from "./gpi.ts";
import { InboundPacketReader } from "./inboundReader.ts";
import { MovementQueue } from "./movementQueue.ts";
import {
  buildLoginInfoBlock,
  buildLogout,
  buildMinimapFlag,
  buildPlayerInfo,
  buildVarp,
} from "./packets.ts";
import { PlayerEntity } from "./playerAppearance.ts";
import type { PlayerProfile } from "./playerProfile.ts";
import type { Scene } from "./scene.ts";

export type { GameSessionOptions, PacketWriter } from "./gameSessionHelpers.ts";

/** Active in-game revision-592 player session handling login burst, movement, and GPI ticks. */
export class GameSession {
  readonly #profile: PlayerProfile;
  readonly #scene: Scene;
  readonly #encodeCipher: IsaacCipher;
  readonly #inbound: InboundPacketReader;
  #frameStyle: FrameStyle;
  readonly #write: PacketWriter;
  readonly #close: () => void;
  readonly #logger: Logger;
  readonly #gpi: PlayerInfoEncoder;
  readonly #player: PlayerEntity;
  readonly #movement: MovementQueue;
  #sequence = 0;
  #closed = false;

  /** Initializes a logged-in player session before sending the login burst. */
  constructor(options: GameSessionOptions) {
    this.#profile = options.profile;
    this.#scene = options.scene;
    this.#encodeCipher = options.encodeCipher;
    this.#inbound = new InboundPacketReader(options.decodeCipher);
    this.#frameStyle = options.frameStyle;
    this.#write = options.write;
    this.#close = options.close;
    this.#logger = options.logger;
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

  /** Player slot index assigned to this session (1..2047). */
  get playerIndex(): number {
    return this.#player.index;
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
    const info = buildLoginInfoBlock(
      this.#player.index,
      this.#profile.member,
      this.#profile.rights,
    );
    const gpiInit = this.#gpi.buildLoginBlock();
    const rebuild = this.#scene.rebuild(this.#player.x, this.#player.z, this.#player.plane, true);
    this.#gpi.rebase(this.#scene.baseX, this.#scene.baseZ);

    const worldPacket = frameServerPacket(
      { opcode: SERVER_OPCODES.REBUILD_NORMAL, body: concatBytes([gpiInit, rebuild.body]) },
      this.#encodeCipher,
    );
    this.#write(concatBytes([info, worldPacket]));

    this.#sendFrameAndState(0, true);
    this.#player.pendingAppearance = true;
    this.#sendPacket(buildPlayerInfo(this.#gpi.buildTick()));

    this.#logger.info("session.entered_world", "Player entered Lumbridge world.", {
      username: this.#profile.username,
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
      this.#logger.warn(
        "session.protocol_error",
        "Closing session after inbound decode error.",
        {},
        error,
      );
      this.markClosed();
      this.#close();
    }
  }

  /** Advances movement, rebuilds the scene if near the build-area edge, and emits {@code PLAYER_INFO}. */
  tick(): void {
    if (this.#closed) {
      return;
    }
    const outcome = this.#movement.stepTick(this.#player, this.#scene.clip);
    const packets: ServerPacket[] = [];
    const rebuilt = this.#scene.needsRebuild(this.#player.x, this.#player.z, this.#player.plane);
    if (rebuilt) {
      const rebuild = this.#scene.rebuild(this.#player.x, this.#player.z, this.#player.plane, true);
      this.#gpi.rebase(this.#scene.baseX, this.#scene.baseZ);
      packets.push(rebuild);
    }
    if (outcome.clearMinimapFlag) {
      packets.push(buildMinimapFlag());
    } else if (rebuilt && this.#movement.destination !== undefined) {
      packets.push(buildMinimapFlagForScene(this.#scene, this.#movement.destination));
    }
    packets.push(buildPlayerInfo(this.#gpi.buildTick()));
    this.#sendMany(packets);
  }

  /** Sends {@code LOGOUT} (opcode 33), marks the session closed, and terminates the connection. */
  logout(): void {
    if (this.#closed) {
      return;
    }
    this.#sendPacket(buildLogout());
    this.#logger.info("session.logout", "Player logged out.", {
      username: this.#profile.username,
      player_index: this.#player.index,
    });
    this.markClosed();
    this.#close();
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
    this.#write(frameServerPacket(packet, this.#encodeCipher));
  }

  #sendMany(packets: readonly ServerPacket[]): void {
    if (packets.length === 0) {
      return;
    }
    this.#write(
      concatBytes(packets.map((packet) => frameServerPacket(packet, this.#encodeCipher))),
    );
  }

  #sendFrameAndState(mode: number, includeMessages: boolean): void {
    this.#sendMany([
      ...buildGameframePackets(this.#frameStyle, mode, () => this.#nextSequence()),
      ...buildPlayerStatePackets(this.#profile, this.#movement.runMode, includeMessages),
    ]);
  }

  #dispatchInbound(opcode: number, body: Uint8Array): void {
    if (this.#closed) {
      return;
    }
    if (opcode === CLIENT_OPCODES.WINDOW_STATUS) {
      const { displayMode, width, height } = parseWindowStatusPacket(body);
      const nextStyle = frameStyleFromDisplayMode(displayMode);
      if (nextStyle !== this.#frameStyle) {
        this.#frameStyle = nextStyle;
        this.#sendFrameAndState(2, false);
        this.#logger.info("session.frame_switched", "Switched active gameframe style.", {
          display_mode: displayMode,
          frame_style: this.#frameStyle,
          width,
          height,
        });
      }
      return;
    }
    if (opcode === CLIENT_OPCODES.WALK_SCENE || opcode === CLIENT_OPCODES.WALK_MINIMAP) {
      const buf = new PacketBuffer(body);
      const ctrlRun = buf.g1() === 1;
      this.#routeTo(buf.g2(), buf.g2(), ctrlRun);
      return;
    }
    if (LOC_OP_OPCODES.has(opcode)) {
      const parsed = parseLocOpPacket(opcode, body);
      this.#routeTo(parsed.x, parsed.z, parsed.run);
      return;
    }
    const buttonOp = IF_BUTTON_OPCODES.get(opcode);
    if (buttonOp !== undefined) {
      this.#handleIfButton(buttonOp, body);
    }
  }

  #routeTo(targetX: number, targetZ: number, ctrlRun: boolean): void {
    const endpoint = this.#movement.routeTo(
      this.#player,
      this.#scene.clip,
      targetX,
      targetZ,
      ctrlRun,
    );
    this.#sendPacket(buildMinimapFlagForScene(this.#scene, endpoint));
  }

  #handleIfButton(op: number, body: Uint8Array): void {
    const hash = new PacketBuffer(body).g4();
    const coord = packPlayerCoord(this.#player.plane, this.#player.x, this.#player.z);
    const action = resolveGameframeButtonAction(
      hash >>> 16,
      hash & 0xffff,
      op,
      this.#frameStyle,
      coord,
      () => this.#nextSequence(),
    );
    if (action.kind === "logout") {
      this.logout();
    } else if (action.kind === "toggle_run") {
      this.#sendPacket(buildVarp(VARP_RUN_MODE, this.#movement.toggleRunMode() ? 1 : 0));
    } else if (action.kind === "packets") {
      this.#sendMany(action.packets);
    } else if (action.kind === "restore_frame") {
      const rebuild = this.#scene.rebuild(this.#player.x, this.#player.z, this.#player.plane, true);
      this.#gpi.rebase(this.#scene.baseX, this.#scene.baseZ);
      const batch: ServerPacket[] = [rebuild];
      if (this.#movement.destination !== undefined) {
        batch.push(buildMinimapFlagForScene(this.#scene, this.#movement.destination));
      }
      this.#sendMany(batch);
      this.#player.pendingAppearance = true;
      this.#sendFrameAndState(2, false);
    }
  }
}
