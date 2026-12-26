import { concatBytes, createPlayerPrivileges, frameServerPacket } from "@open592/protocol";
import type { ClientCheatPacket, PlayerSnapshot, ServerPacket } from "@open592/protocol";

import { VARP_RUN_MODE } from "./gameframe.ts";
import type { FrameStyle } from "./gameframe.ts";
import type { GameSessionOptions } from "./gameSessionHelpers.ts";
import { PlayerInfoEncoder } from "./gpi.ts";
import { InboundPacketReader } from "./inboundReader.ts";
import { createPlayerMessenger } from "./messaging.ts";
import type { PlayerMessenger } from "./messaging.ts";
import { MovementQueue } from "./movementQueue.ts";
import {
  buildLogout,
  buildMinimapFlag,
  buildSynthSound,
  buildUpdateRebootTimer,
} from "./packets.ts";
import { PlayerEntity } from "./playerAppearance.ts";
import {
  advanceSessionTick,
  dispatchSessionPacket,
  emitSessionLoginBurst,
} from "./sessionDispatch.ts";
import type { SessionRuntimeBridge } from "./sessionDispatch.ts";
import { buildPlayerSnapshot } from "./sessionSnapshot.ts";
import { LivePlayerState } from "./sessionState.ts";
import { TELEPORT_STYLES, TeleportController } from "./teleport.ts";
import type { SynthSoundRequest, TeleportDestination, TeleportStyle } from "./teleport.ts";

export type { GameSessionOptions, PacketWriter } from "./gameSessionHelpers.ts";

/** Active in-game revision-592 player session handling login burst, movement, teleporting, messaging, and GPI ticks. */
export class GameSession {
  /** Live player entity holding coordinates, privileges, appearance, and pending GPI masks. */
  readonly player: PlayerEntity;
  /** Mutable live skills, varps, varbits, and run energy state synced to persistence snapshots. */
  readonly state: LivePlayerState;
  /** Unified chatbox and developer console messaging facade. */
  readonly messages: PlayerMessenger;
  /** Active scene window and collision grid for this session. */
  readonly scene: GameSessionOptions["scene"];

  readonly #options: GameSessionOptions;
  readonly #inbound: InboundPacketReader;
  readonly #gpi: PlayerInfoEncoder;
  readonly #movement: MovementQueue;
  readonly #teleport = new TeleportController();
  readonly #bridge: SessionRuntimeBridge;
  #frameStyle: FrameStyle;
  #saveSeq: number;
  #sequence = 0;
  #closed = false;

  /** Initializes a logged-in player session before sending the login burst. */
  constructor(options: GameSessionOptions) {
    this.#options = options;
    this.scene = options.scene;
    this.#inbound = new InboundPacketReader(options.decodeCipher);
    this.#frameStyle = options.frameStyle;
    this.#saveSeq = options.initialSaveSeq ?? 0;
    this.#gpi = new PlayerInfoEncoder(options.playerIndex);
    this.player = new PlayerEntity(
      options.playerIndex,
      options.profile.spawnX,
      options.profile.spawnZ,
      options.profile.spawnPlane,
      options.profile.appearance,
      createPlayerPrivileges(options.profile.rights, options.profile.playerModLevel ?? 0),
    );
    this.#gpi.addPlayer(this.player);
    this.state = new LivePlayerState(options.profile);
    this.#movement = new MovementQueue((options.profile.varps.get(VARP_RUN_MODE) ?? 0) !== 0);
    this.messages = createPlayerMessenger((packets) => {
      this.sendPackets(packets);
    });
    this.#bridge = this.#createBridge(options);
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
    return this.player.index;
  }

  /** Active client gameframe style. */
  get frameStyle(): FrameStyle {
    return this.#frameStyle;
  }

  /** True while an animated multi-tick teleport is in progress and movement is locked. */
  get isTeleporting(): boolean {
    return this.#teleport.isLocked;
  }

  /** Current absolute player X coordinate. */
  get x(): number {
    return this.player.x;
  }

  /** Current absolute player Z coordinate. */
  get z(): number {
    return this.player.z;
  }

  /** Current player plane (0..3). */
  get plane(): number {
    return this.player.plane;
  }

  /** Advances and returns the next per-account save sequence number. */
  nextSaveSeq(): number {
    this.#saveSeq += 1;
    return this.#saveSeq;
  }

  /** Allocates and returns the next monotonic 16-bit interface sequence number. */
  nextSequence(): number {
    this.#sequence = (this.#sequence + 1) & 0xffff;
    return this.#sequence;
  }

  /** Captures an immutable {@link PlayerSnapshot} of this player's live world state for checkpointing. */
  captureSnapshot(): PlayerSnapshot {
    return buildPlayerSnapshot(this.player, this.state, this.#movement.runMode);
  }

  /** Sends the 10 inline info bytes, login world packet, gameframe, player state, and initial GPI. */
  sendLoginBurst(): void {
    emitSessionLoginBurst(this.#bridge, this.#options.encodeCipher);
  }

  /** Initiates an instant or animated teleport shared by dev tools, teletabs, and spells. */
  teleport(
    destination: TeleportDestination,
    style: TeleportStyle = TELEPORT_STYLES.instant,
  ): boolean {
    if (this.#closed) {
      return false;
    }
    const hadDestination = this.#movement.destination !== undefined;
    const started = this.#teleport.start(destination, style, this.player, (sound) => {
      this.playSound(sound);
    });
    if (!started) {
      return false;
    }
    this.#movement.clear();
    if (hadDestination) {
      this.sendPackets([buildMinimapFlag()]);
    }
    return true;
  }

  /** Plays an Archive 4 synth sound effect via {@code SYNTH_SOUND (19)}. */
  playSound(sound: SynthSoundRequest): void {
    this.sendPackets([
      buildSynthSound(sound.id, sound.loops ?? 1, sound.delayCycles ?? 0, sound.volume ?? 255),
    ]);
  }

  /** Forces an immediate {@code REBUILD_NORMAL} scene refresh centered on the player. */
  forceRebuildScene(): void {
    this.sendPackets([this.#rebuildScene()]);
  }

  /** Sends one or more server packets framed with this session's ISAAC cipher. */
  sendPackets(packets: readonly ServerPacket[]): void {
    if (!this.#closed && packets.length > 0) {
      this.#options.write(
        concatBytes(packets.map((p) => frameServerPacket(p, this.#options.encodeCipher))),
      );
    }
  }

  /** Feeds raw incoming client TCP bytes into the ISAAC packet framer and dispatches handlers. */
  handleData(chunk: Uint8Array): void {
    if (this.#closed) {
      return;
    }
    try {
      for (const packet of this.#inbound.feed(chunk)) {
        dispatchSessionPacket(this.#bridge, packet.opcode, packet.body);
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

  /** Advances teleportation and movement, rebuilds the scene if needed, and emits {@code PLAYER_INFO}. */
  tick(): void {
    advanceSessionTick(this.#bridge);
  }

  /** Transmits {@code UPDATE_REBOOT_TIMER} (opcode 92) with remaining 600ms ticks. */
  sendRebootTimer(ticks: number): void {
    this.sendPackets([buildUpdateRebootTimer(ticks)]);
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
      this.sendPackets([buildLogout()]);
    }
    this.#options.logger.info("session.logout", "Player logged out.", {
      username: this.#options.profile.username,
      player_index: this.player.index,
    });
    this.markClosed();
    this.#options.close();
  }

  /** Marks this session closed so further ticks or socket callbacks become no-ops. */
  markClosed(): void {
    this.#closed = true;
  }

  #rebuildScene(): ServerPacket {
    const rebuild = this.scene.rebuild(this.player.x, this.player.z, this.player.plane, true);
    this.#gpi.rebase(this.scene.baseX, this.scene.baseZ);
    return rebuild;
  }

  #handleCheat(packet: ClientCheatPacket, rawBody: Uint8Array): void {
    if (this.#options.onClientCheat !== undefined) {
      this.#options.onClientCheat(rawBody);
      return;
    }
    this.#options.world?.dispatchClientCheat(this, packet, this.#options.logger);
  }

  #createBridge(options: GameSessionOptions): SessionRuntimeBridge {
    return {
      options,
      player: this.player,
      state: this.state,
      gpi: this.#gpi,
      movement: this.#movement,
      teleport: this.#teleport,
      getFrameStyle: () => this.#frameStyle,
      setFrameStyle: (next) => {
        this.#frameStyle = next;
      },
      nextSequence: () => this.nextSequence(),
      sendPackets: (packets) => {
        this.sendPackets(packets);
      },
      rebuildScene: () => this.#rebuildScene(),
      logout: () => {
        this.logout();
      },
      isClosed: () => this.#closed,
      handleCheat: (packet, rawBody) => {
        this.#handleCheat(packet, rawBody);
      },
    };
  }
}
