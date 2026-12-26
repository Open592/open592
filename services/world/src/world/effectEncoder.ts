import type { PlayerEffect } from "@open592/engine";
import type { ServerPacket } from "@open592/protocol";

import { rootInterfaceForStyle } from "./gameframe.ts";
import type { FrameStyle } from "./gameframe.ts";
import { buildMinimapFlagForScene } from "./gameSessionHelpers.ts";
import {
  SUB_INTERFACE_TYPE,
  buildChunkedMessages,
  buildDebugServerTriggers,
  buildIfCloseSub,
  buildIfOpenSub,
  buildLogout,
  buildRunClientScript,
  buildSynthSound,
  buildUpdateRebootTimer,
  buildUpdateRunEnergy,
  buildUpdateStat,
  buildVarbit,
  buildVarc,
  buildVarp,
} from "./packets.ts";
import type { Scene } from "./scene.ts";

/** Session-scoped wire encoding hooks required to serialize {@link PlayerEffect}s into rev-592 packets. */
export interface EffectEncodeContext {
  /** Active client gameframe style (determines modal slot index and root interface). */
  readonly frameStyle: FrameStyle;
  /** Active scene window used to rebase minimap flags and rebuild map packets. */
  readonly scene: Scene;
  /** Allocates the next monotonic 16-bit interface sequence number. */
  nextSequence(): number;
  /** Rebuilds the active scene and rebases GPI when {@code rebuild_scene} is requested. */
  rebuildScene(): ServerPacket;
}

/** Translates transport-free engine {@link PlayerEffect} intents into revision-592 {@link ServerPacket}s. */
export function encodePlayerEffects(
  effects: readonly PlayerEffect[],
  ctx: EffectEncodeContext,
): ServerPacket[] {
  const packets: ServerPacket[] = [];
  for (const effect of effects) {
    switch (effect.kind) {
      case "message":
        packets.push(...buildChunkedMessages(effect.text, effect.messageKind, effect.sender));
        break;
      case "stat":
        packets.push(buildUpdateStat(effect.skillId, effect.level, effect.experience));
        break;
      case "varp":
        packets.push(buildVarp(effect.id, effect.value));
        break;
      case "varbit":
        packets.push(buildVarbit(effect.id, effect.value));
        break;
      case "varc":
        packets.push(buildVarc(effect.id, effect.value, ctx.nextSequence()));
        break;
      case "run_energy":
        packets.push(buildUpdateRunEnergy(effect.energy));
        break;
      case "sound":
        packets.push(buildSynthSound(effect.id, effect.loops, effect.delayCycles, effect.volume));
        break;
      case "minimap_flag":
        packets.push(
          buildMinimapFlagForScene(
            ctx.scene,
            effect.coord === undefined ? undefined : { x: effect.coord.x, z: effect.coord.z },
          ),
        );
        break;
      case "rebuild_scene":
        packets.push(ctx.rebuildScene());
        break;
      case "if_open_sub": {
        const slot = ctx.frameStyle === "fixed" ? 16 : 8;
        packets.push(
          buildIfOpenSub(
            rootInterfaceForStyle(ctx.frameStyle),
            slot,
            effect.interfaceId,
            effect.modal ? SUB_INTERFACE_TYPE.MODAL : SUB_INTERFACE_TYPE.PERSISTENT,
            ctx.nextSequence(),
          ),
        );
        break;
      }
      case "if_close_modal": {
        const slot = ctx.frameStyle === "fixed" ? 16 : 8;
        packets.push(
          buildIfCloseSub(rootInterfaceForStyle(ctx.frameStyle), slot, ctx.nextSequence()),
        );
        break;
      }
      case "run_cs2":
        packets.push(buildRunClientScript(effect.scriptId, effect.args, ctx.nextSequence()));
        break;
      case "debug_triggers":
        packets.push(
          buildDebugServerTriggers(
            effect.interfaceId,
            effect.startComp,
            [effect.mask],
            ctx.nextSequence(),
          ),
        );
        break;
      case "reboot_timer":
        packets.push(buildUpdateRebootTimer(effect.ticks));
        break;
      case "logout":
        packets.push(buildLogout());
        break;
    }
  }
  return packets;
}
