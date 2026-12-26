import { MAX_SKILL_LEVEL, SKILL_NAMES, STAFF_RIGHTS } from "@open592/protocol";

import { rootInterfaceForStyle } from "../../gameframe.ts";
import {
  SUB_INTERFACE_TYPE,
  buildDebugServerTriggers,
  buildIfCloseSub,
  buildIfOpenSub,
  buildRunClientScript,
  buildVarc,
} from "../../packets.ts";
import { resolveSkillId } from "../../sessionState.ts";
import type { DevCommand, DevCommandContext } from "../types.ts";

function parseIntArg(raw: string | undefined): number | undefined {
  if (raw === undefined || !/^-?\d+$/u.test(raw)) {
    return undefined;
  }
  const value = Number(raw);
  return Number.isSafeInteger(value) ? value : undefined;
}

function parseHexOrInt(raw: string | undefined): number | undefined {
  if (raw === undefined) {
    return undefined;
  }
  const trimmed = raw.trim().toLowerCase();
  if (/^0x[0-9a-f]+$/u.test(trimmed)) {
    return Number.parseInt(trimmed.slice(2), 16);
  }
  return parseIntArg(trimmed);
}

function executeSetStat(ctx: DevCommandContext, args: readonly string[]): void {
  const skillArg = args[0]?.toLowerCase();
  const level = parseIntArg(args[1]);
  if (skillArg === undefined || level === undefined || level < 1 || level > MAX_SKILL_LEVEL) {
    ctx.output.error(`Usage: setstat <skill|id|all> <1..${MAX_SKILL_LEVEL}>`);
    return;
  }
  if (skillArg === "all") {
    ctx.session.sendPackets(ctx.session.state.setAllSkills(ctx.player, level));
    ctx.output.print(`Set all ${SKILL_NAMES.length} skills to level ${level}.`);
    return;
  }
  const skillId = resolveSkillId(skillArg);
  if (skillId === undefined) {
    ctx.output.error(`Unknown skill '${skillArg}'.`);
    return;
  }
  ctx.session.sendPackets([ctx.session.state.setSkill(ctx.player, skillId, level)]);
  ctx.output.print(`Set ${SKILL_NAMES[skillId] ?? skillId} to level ${level}.`);
}

function executeCs2(ctx: DevCommandContext, args: readonly string[]): void {
  const scriptId = parseIntArg(args[0]);
  if (scriptId === undefined || scriptId < 0) {
    ctx.output.error("Usage: cs2 <scriptId> [intOrStringArgs...]");
    return;
  }
  const parsedArgs: (number | string)[] = args.slice(1).map((token) => parseIntArg(token) ?? token);
  ctx.session.sendPackets([buildRunClientScript(scriptId, parsedArgs, ctx.session.nextSequence())]);
  ctx.output.print(`Sent RUNCLIENTSCRIPT ${scriptId} (${parsedArgs.length} arg(s)).`);
}

/** Creates player/UI mutation commands ({@code setstat}, {@code master}, {@code varp}, {@code varbit}, {@code varc}, {@code runenergy}, {@code ifopen}, {@code ifclose}, {@code cs2}, {@code triggers}). */
export function createPlayerStateCommands(): readonly DevCommand[] {
  return [
    {
      name: "setstat",
      aliases: ["advancestat"],
      category: "player",
      minRights: STAFF_RIGHTS.JAGEX_MOD,
      usage: "setstat <skill|all> <1..99>",
      summary: "Set one or all skills to the given level (recalculates combat level).",
      execute: executeSetStat,
    },
    {
      name: "master",
      category: "player",
      minRights: STAFF_RIGHTS.JAGEX_MOD,
      usage: "master",
      summary: "Set every skill to level 99.",
      execute(ctx): void {
        ctx.session.sendPackets(ctx.session.state.setAllSkills(ctx.player, MAX_SKILL_LEVEL));
        ctx.output.print("Set all skills to 99.");
      },
    },
    {
      name: "varp",
      category: "player",
      minRights: STAFF_RIGHTS.JAGEX_MOD,
      usage: "varp <id> <value>",
      summary: "Set a persistent player varp and transmit it to the client.",
      execute(ctx, args): void {
        const id = parseIntArg(args[0]);
        const value = parseIntArg(args[1]);
        if (id === undefined || value === undefined || id < 0) {
          ctx.output.error("Usage: varp <id> <value>");
          return;
        }
        ctx.session.sendPackets([ctx.session.state.setVarp(id, value)]);
        ctx.output.print(`Set varp[${id}] = ${value}.`);
      },
    },
    {
      name: "varbit",
      category: "player",
      minRights: STAFF_RIGHTS.JAGEX_MOD,
      usage: "varbit <id> <value>",
      summary: "Set a persistent player varbit and transmit it to the client.",
      execute(ctx, args): void {
        const id = parseIntArg(args[0]);
        const value = parseIntArg(args[1]);
        if (id === undefined || value === undefined || id < 0) {
          ctx.output.error("Usage: varbit <id> <value>");
          return;
        }
        ctx.session.sendPackets([ctx.session.state.setVarbit(id, value)]);
        ctx.output.print(`Set varbit[${id}] = ${value}.`);
      },
    },
    {
      name: "varc",
      category: "player",
      minRights: STAFF_RIGHTS.JAGEX_MOD,
      usage: "varc <id> <value>",
      summary: "Send VARC_SMALL or VARC_LARGE to update a client variable.",
      execute(ctx, args): void {
        const id = parseIntArg(args[0]);
        const value = parseIntArg(args[1]);
        if (id === undefined || value === undefined || id < 0) {
          ctx.output.error("Usage: varc <id> <value>");
          return;
        }
        ctx.session.sendPackets([buildVarc(id, value, ctx.session.nextSequence())]);
        ctx.output.print(`Sent varc[${id}] = ${value}.`);
      },
    },
    {
      name: "runenergy",
      aliases: ["energy"],
      category: "player",
      minRights: STAFF_RIGHTS.JAGEX_MOD,
      usage: "runenergy <0..100>",
      summary: "Set run energy percentage.",
      execute(ctx, args): void {
        const value = parseIntArg(args[0]);
        if (value === undefined || value < 0 || value > 100) {
          ctx.output.error("Usage: runenergy <0..100>");
          return;
        }
        ctx.session.sendPackets([ctx.session.state.setRunEnergy(value)]);
        ctx.output.print(`Run energy set to ${value}%.`);
      },
    },
    {
      name: "ifopen",
      aliases: ["inter"],
      category: "player",
      minRights: STAFF_RIGHTS.JAGEX_MOD,
      usage: "ifopen <interfaceId>",
      summary: "Mount an Archive 3 interface into the primary modal slot.",
      execute(ctx, args): void {
        const id = parseIntArg(args[0]);
        if (id === undefined || id < 0 || id > 65_535) {
          ctx.output.error("Usage: ifopen <interfaceId>");
          return;
        }
        const slot = ctx.session.frameStyle === "fixed" ? 16 : 8;
        ctx.session.sendPackets([
          buildIfOpenSub(
            rootInterfaceForStyle(ctx.session.frameStyle),
            slot,
            id,
            SUB_INTERFACE_TYPE.MODAL,
            ctx.session.nextSequence(),
          ),
        ]);
        ctx.output.print(`Opened modal interface ${id}.`);
      },
    },
    {
      name: "ifclose",
      category: "player",
      minRights: STAFF_RIGHTS.JAGEX_MOD,
      usage: "ifclose",
      summary: "Close the primary modal interface slot.",
      execute(ctx): void {
        const slot = ctx.session.frameStyle === "fixed" ? 16 : 8;
        ctx.session.sendPackets([
          buildIfCloseSub(
            rootInterfaceForStyle(ctx.session.frameStyle),
            slot,
            ctx.session.nextSequence(),
          ),
        ]);
        ctx.output.print("Closed modal interface slot.");
      },
    },
    {
      name: "cs2",
      category: "player",
      minRights: STAFF_RIGHTS.JAGEX_MOD,
      usage: "cs2 <scriptId> [args...]",
      summary: "Invoke a CS2 script via RUNCLIENTSCRIPT (27).",
      execute: executeCs2,
    },
    {
      name: "triggers",
      category: "player",
      minRights: STAFF_RIGHTS.JAGEX_MOD,
      usage: "triggers <ifId> <compId> <maskHex>",
      summary: "Send DEBUG_SERVER_TRIGGERS (88) mask for WIP CS2 inspection.",
      execute(ctx, args): void {
        const ifId = parseIntArg(args[0]);
        const compId = parseIntArg(args[1]);
        const mask = parseHexOrInt(args[2]);
        if (ifId === undefined || compId === undefined || mask === undefined) {
          ctx.output.error("Usage: triggers <ifId> <compId> <maskHex>");
          return;
        }
        ctx.session.sendPackets([
          buildDebugServerTriggers(ifId, compId, [mask], ctx.session.nextSequence()),
        ]);
        ctx.output.print(
          `Sent DEBUG_SERVER_TRIGGERS for ${ifId}:${compId} = 0x${mask.toString(16)}.`,
        );
      },
    },
  ];
}
