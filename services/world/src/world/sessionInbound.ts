import {
  CLIENT_OPCODES,
  IF_BUTTON_OPCODES,
  LOC_OP_OPCODES,
  PacketBuffer,
  decodeClientCheat,
} from "@open592/protocol";
import type { ClientCheatPacket, ServerPacket } from "@open592/protocol";

import { frameStyleFromDisplayMode } from "./gameframe.ts";
import type { FrameStyle } from "./gameframe.ts";
import {
  packPlayerCoord,
  parseLocOpPacket,
  parseWindowStatusPacket,
  resolveGameframeButtonAction,
} from "./gameSessionHelpers.ts";

/** Callbacks exposing mutable {@link GameSession} operations to the inbound packet dispatcher. */
export interface SessionInboundContext {
  /** Current player world coordinates. */
  readonly player: { readonly plane: number; readonly x: number; readonly z: number };
  /** Active client gameframe style. */
  readonly frameStyle: FrameStyle;
  /** Allocates the next monotonic 16-bit interface sequence number. */
  nextSequence(): number;
  /** Switches the active gameframe after {@code WINDOW_STATUS}. */
  switchFrameStyle(nextStyle: FrameStyle, displayMode: number, width: number, height: number): void;
  /** Routes player movement toward {@code (targetX, targetZ)}. */
  routeTo(targetX: number, targetZ: number, ctrlRun: boolean): void;
  /** Initiates session logout. */
  logout(): void;
  /** Toggles player run mode and sends the updated varp. */
  toggleRun(): void;
  /** Enqueues one or more framed outbound packets. */
  sendMany(packets: readonly ServerPacket[]): void;
  /** Rebuilds scene and restores the primary gameframe after closing world map. */
  restoreFrame(): void;
  /** Dispatches a decoded {@code CLIENT_CHEAT} (opcode 78) developer console or JMod shortcut command. */
  handleClientCheat(packet: ClientCheatPacket, rawBody: Uint8Array): void;
}

/** Dispatches a single decoded client-to-server packet against {@code ctx}. */
export function dispatchSessionInboundPacket(
  opcode: number,
  body: Uint8Array,
  ctx: SessionInboundContext,
): void {
  if (opcode === CLIENT_OPCODES.WINDOW_STATUS) {
    const { displayMode, width, height } = parseWindowStatusPacket(body);
    const nextStyle = frameStyleFromDisplayMode(displayMode);
    if (nextStyle !== ctx.frameStyle) {
      ctx.switchFrameStyle(nextStyle, displayMode, width, height);
    }
    return;
  }
  if (opcode === CLIENT_OPCODES.CLIENT_CHEAT) {
    ctx.handleClientCheat(decodeClientCheat(body), body);
    return;
  }
  if (opcode === CLIENT_OPCODES.WALK_SCENE || opcode === CLIENT_OPCODES.WALK_MINIMAP) {
    const buf = new PacketBuffer(body);
    const ctrlRun = buf.g1() === 1;
    ctx.routeTo(buf.g2(), buf.g2(), ctrlRun);
    return;
  }
  if (LOC_OP_OPCODES.has(opcode)) {
    const parsed = parseLocOpPacket(opcode, body);
    ctx.routeTo(parsed.x, parsed.z, parsed.run);
    return;
  }
  const buttonOp = IF_BUTTON_OPCODES.get(opcode);
  if (buttonOp === undefined) {
    return;
  }
  const hash = new PacketBuffer(body).g4();
  const coord = packPlayerCoord(ctx.player.plane, ctx.player.x, ctx.player.z);
  const action = resolveGameframeButtonAction(
    hash >>> 16,
    hash & 0xffff,
    buttonOp,
    ctx.frameStyle,
    coord,
    () => ctx.nextSequence(),
  );
  if (action.kind === "logout") {
    ctx.logout();
  } else if (action.kind === "toggle_run") {
    ctx.toggleRun();
  } else if (action.kind === "packets") {
    ctx.sendMany(action.packets);
  } else if (action.kind === "restore_frame") {
    ctx.restoreFrame();
  }
}
