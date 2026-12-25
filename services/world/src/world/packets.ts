import { PacketBuffer, SERVER_OPCODES } from "@open592/protocol";
import type { ServerPacket, XteaKey } from "@open592/protocol";

/** Build-area widths indexed by the {@code REBUILD_NORMAL} size byte. */
export const BUILD_SIZES: readonly number[] = [104, 120, 136, 168];

/** Default build-area index (104x104 tiles). */
export const DEFAULT_BUILD_SIZE_INDEX = 0;

/** Default build-area width in tiles. */
export const DEFAULT_BUILD_SIZE = 104;

/** Sub-interface persistence types for {@code IF_OPENSUB}. */
export const SUB_INTERFACE_TYPE = {
  MODAL: 0,
  PERSISTENT: 1,
} as const;

/** Optional account & world flags encoded into the 10-byte {@code loginok} info block. */
export interface LoginInfoBlockOptions {
  /** Staff rights level (0 player, 1 player moderator, 2 Jagex moderator). */
  readonly rights?: number;
  /** Player moderator tier byte (5..9 treated as pmod levels by CS2). */
  readonly playerModLevel?: number;
  /** Whether quickchat restriction is active for the account. */
  readonly isQuickChatRestricted?: boolean;
  /** Whether quickchat restriction is overridden for this session. */
  readonly isQuickChatOverride?: boolean;
  /** Whether the account is under 13. */
  readonly isUnder13?: boolean;
  /** Whether free-form chat input is muted. */
  readonly isChatMuted?: boolean;
  /** Whether the account has active membership. */
  readonly isMembersAccount?: boolean;
  /** Whether the destination world is a members world. */
  readonly isMembersWorld?: boolean;
}

/** Builds the 10 inline info bytes sent immediately after login status {@code 2}. */
export function buildLoginInfoBlock(
  selfIndex: number,
  member = true,
  rights = 0,
  extra?: LoginInfoBlockOptions,
): Uint8Array {
  const buf = new PacketBuffer(10);
  buf.p1(extra?.rights ?? rights);
  buf.p1(extra?.playerModLevel ?? 0);
  buf.p1(extra?.isQuickChatRestricted === true ? 1 : 0);
  buf.p1(extra?.isQuickChatOverride === true ? 1 : 0);
  buf.p1(extra?.isUnder13 === true ? 1 : 0);
  buf.p1(extra?.isChatMuted === true ? 1 : 0);
  buf.p2(selfIndex);
  buf.p1((extra?.isMembersAccount ?? member) ? 1 : 0);
  buf.p1((extra?.isMembersWorld ?? member) ? 1 : 0);
  return buf.toUint8Array();
}

/** Builds {@code REBUILD_NORMAL} (opcode 13) with XTEA keys in client mapX-outer, mapZ-inner order. */
export function buildRebuildNormal(
  zoneX: number,
  zoneZ: number,
  keys: readonly XteaKey[],
  force = true,
  sizeIndex: number = DEFAULT_BUILD_SIZE_INDEX,
): ServerPacket {
  const buf = new PacketBuffer(6 + keys.length * 16);
  buf.p1Alt3(sizeIndex);
  buf.p2Alt2(zoneX);
  buf.p2Alt3(zoneZ);
  buf.p1Alt1(force ? 1 : 0);
  for (const key of keys) {
    buf.p4(key[0]).p4(key[1]).p4(key[2]).p4(key[3]);
  }
  return { opcode: SERVER_OPCODES.REBUILD_NORMAL, body: buf.toUint8Array() };
}

/** Builds {@code PLAYER_INFO} (opcode 97) wrapping an encoded GPI body. */
export function buildPlayerInfo(body: Uint8Array): ServerPacket {
  return { opcode: SERVER_OPCODES.PLAYER_INFO, body };
}

/** Builds {@code MINIMAP_FLAG} (opcode 84); pass {@code undefined} coordinates to clear the flag. */
export function buildMinimapFlag(localX?: number, localZ?: number): ServerPacket {
  const buf = new PacketBuffer(2);
  if (localX === undefined || localZ === undefined) {
    buf.p1(255).p1Alt2(255);
  } else {
    buf.p1(localX & 0xff).p1Alt2(localZ & 0xff);
  }
  return { opcode: SERVER_OPCODES.MINIMAP_FLAG, body: buf.toUint8Array() };
}

/** Builds {@code IF_OPENTOP} (opcode 102) opening a root gameframe or full-screen interface. */
export function buildIfOpenTop(interfaceId: number, mode = 0, sequence = 0): ServerPacket {
  const buf = new PacketBuffer(5);
  buf.p1(mode).p2Alt1(sequence).p2Alt1(interfaceId);
  return { opcode: SERVER_OPCODES.IF_OPENTOP, body: buf.toUint8Array() };
}

/** Builds {@code IF_OPENSUB} (opcode 22) slotting a sub-interface into {@code parent:component}. */
export function buildIfOpenSub(
  parent: number,
  component: number,
  interfaceId: number,
  subType: number = SUB_INTERFACE_TYPE.PERSISTENT,
  sequence = 0,
): ServerPacket {
  const buf = new PacketBuffer(9);
  buf
    .p1Alt3(subType)
    .p2Alt2(sequence)
    .p4((parent << 16) | component)
    .p2Alt1(interfaceId);
  return { opcode: SERVER_OPCODES.IF_OPENSUB, body: buf.toUint8Array() };
}

/** Builds {@code IF_CLOSESUB} (opcode 44) closing the interface inside {@code parent:component}. */
export function buildIfCloseSub(parent: number, component: number, sequence = 0): ServerPacket {
  const buf = new PacketBuffer(6);
  buf.p2(sequence).p4((parent << 16) | component);
  return { opcode: SERVER_OPCODES.IF_CLOSESUB, body: buf.toUint8Array() };
}

/** Builds {@code IF_SETHIDE} (opcode 41) toggling visibility on {@code parent:component}. */
export function buildIfSetHide(
  parent: number,
  component: number,
  hidden: boolean,
  sequence = 0,
): ServerPacket {
  const buf = new PacketBuffer(7);
  buf
    .p1Alt3(hidden ? 1 : 0)
    .p4Alt3((parent << 16) | component)
    .p2Alt2(sequence);
  return { opcode: SERVER_OPCODES.IF_SETHIDE, body: buf.toUint8Array() };
}

/** Builds {@code RUNCLIENTSCRIPT} (opcode 27) invoking a CS2 script with reversed argument order. */
export function buildRunClientScript(
  scriptId: number,
  args: readonly (number | string)[] = [],
  sequence = 0,
): ServerPacket {
  const buf = new PacketBuffer(32);
  buf.p2(sequence);
  let types = "";
  for (const arg of args) {
    types += typeof arg === "string" ? "s" : "i";
  }
  buf.pjstr(types);
  for (let i = args.length - 1; i >= 0; i -= 1) {
    const arg = args[i];
    if (typeof arg === "string") {
      buf.pjstr(arg);
    } else if (arg !== undefined) {
      buf.p4(arg);
    }
  }
  buf.p4(scriptId);
  return { opcode: SERVER_OPCODES.RUNCLIENTSCRIPT, body: buf.toUint8Array() };
}

/** Builds {@code VARC_SMALL} (12) or {@code VARC_LARGE} (52) depending on signed byte range. */
export function buildVarc(varcId: number, value: number, sequence = 0): ServerPacket {
  if (value >= -128 && value <= 127) {
    const buf = new PacketBuffer(5);
    buf.p2Alt3(sequence).p2(varcId).p1Alt3(value);
    return { opcode: SERVER_OPCODES.VARC_SMALL, body: buf.toUint8Array() };
  }
  const buf = new PacketBuffer(8);
  buf.p2Alt2(sequence).p2Alt1(varcId).p4Alt1(value);
  return { opcode: SERVER_OPCODES.VARC_LARGE, body: buf.toUint8Array() };
}

/** Builds {@code TOPLEVEL_VARTRANSMIT} (opcode 7) reconciling gameframe vartransmit scripts. */
export function buildToplevelVarTransmit(): ServerPacket {
  return { opcode: SERVER_OPCODES.TOPLEVEL_VARTRANSMIT, body: new Uint8Array(0) };
}

/** Builds {@code UPDATE_STAT} (opcode 9) setting a skill's current level and total XP. */
export function buildUpdateStat(skillId: number, level: number, experience: number): ServerPacket {
  const buf = new PacketBuffer(6);
  buf.p4Alt1(experience).p1Alt1(skillId).p1Alt3(level);
  return { opcode: SERVER_OPCODES.UPDATE_STAT, body: buf.toUint8Array() };
}

/** Builds {@code VARP_SMALL} (40) or {@code VARP_LARGE} (79) depending on signed byte range. */
export function buildVarp(varpId: number, value: number): ServerPacket {
  if (value >= -128 && value <= 127) {
    const buf = new PacketBuffer(3);
    buf.p2(varpId).p1Alt2(value);
    return { opcode: SERVER_OPCODES.VARP_SMALL, body: buf.toUint8Array() };
  }
  const buf = new PacketBuffer(6);
  buf.p4Alt2(value).p2Alt1(varpId);
  return { opcode: SERVER_OPCODES.VARP_LARGE, body: buf.toUint8Array() };
}

/** Builds {@code VARBIT_SMALL} (14) or {@code VARBIT_LARGE} (85) depending on byte range. */
export function buildVarbit(varbitId: number, value: number): ServerPacket {
  if (value >= 0 && value <= 255) {
    const buf = new PacketBuffer(3);
    buf.p2(varbitId).p1(value);
    return { opcode: SERVER_OPCODES.VARBIT_SMALL, body: buf.toUint8Array() };
  }
  const buf = new PacketBuffer(6);
  buf.p2Alt3(varbitId).p4Alt1(value);
  return { opcode: SERVER_OPCODES.VARBIT_LARGE, body: buf.toUint8Array() };
}

/** Builds {@code UPDATE_RUNENERGY} (opcode 18) clamping energy to {@code 0..100}. */
export function buildUpdateRunEnergy(energy: number): ServerPacket {
  const clamped = Math.max(0, Math.min(100, Math.trunc(energy)));
  return { opcode: SERVER_OPCODES.UPDATE_RUNENERGY, body: new Uint8Array([clamped]) };
}

/** Builds {@code UPDATE_RUNWEIGHT} (opcode 96) with weight in kilograms. */
export function buildUpdateRunWeight(kilograms: number): ServerPacket {
  const buf = new PacketBuffer(2);
  buf.p2(kilograms & 0xffff);
  return { opcode: SERVER_OPCODES.UPDATE_RUNWEIGHT, body: buf.toUint8Array() };
}

/** Builds {@code MESSAGE} (opcode 26) sending a plain CP1252 chatbox line (kind 0 = game message). */
export function buildMessageGame(text: string, kind = 0, sender = ""): ServerPacket {
  const buf = new PacketBuffer(16 + text.length);
  buf.pSmart1Or2(kind).p4(0);
  if (sender.length > 0) {
    buf.p1(0x1).pjstr(sender);
  } else {
    buf.p1(0);
  }
  buf.pjstr(text);
  return { opcode: SERVER_OPCODES.MESSAGE, body: buf.toUint8Array() };
}

/** Builds {@code UPDATE_REBOOT_TIMER} (opcode 92) setting the system-update countdown in 600ms ticks. */
export function buildUpdateRebootTimer(ticks: number): ServerPacket {
  const buf = new PacketBuffer(2);
  buf.p2(Math.max(0, Math.min(0xffff, Math.trunc(ticks))));
  return { opcode: SERVER_OPCODES.UPDATE_REBOOT_TIMER, body: buf.toUint8Array() };
}

/** Builds {@code LOGOUT} (opcode 33) requesting client session teardown. */
export function buildLogout(): ServerPacket {
  return { opcode: SERVER_OPCODES.LOGOUT, body: new Uint8Array(0) };
}
