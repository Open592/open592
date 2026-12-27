import { resolveSkillId } from "@open592/engine";
import type { CommandEvent, ContentRegistrar } from "@open592/engine";
import { MAX_SKILL_LEVEL, SKILL_NAMES, STAFF_RIGHTS } from "@open592/protocol";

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

function executeSetStat({ player, args }: CommandEvent): void {
  const skillArg = args[0]?.toLowerCase();
  const level = parseIntArg(args[1]);
  if (skillArg === undefined || level === undefined || level < 1 || level > MAX_SKILL_LEVEL) {
    player.messages.console.error(`Usage: setstat <skill|id|all> <1..${MAX_SKILL_LEVEL}>`);
    return;
  }
  if (skillArg === "all") {
    player.setAllSkills(level);
    player.messages.console.print(`Set all ${SKILL_NAMES.length} skills to level ${level}.`);
    return;
  }
  const skillId = resolveSkillId(skillArg);
  if (skillId === undefined) {
    player.messages.console.error(`Unknown skill '${skillArg}'.`);
    return;
  }
  player.setSkill(skillId, level);
  player.messages.console.print(`Set ${SKILL_NAMES[skillId] ?? skillId} to level ${level}.`);
}

function executeCs2({ player, args }: CommandEvent): void {
  const scriptId = parseIntArg(args[0]);
  if (scriptId === undefined || scriptId < 0) {
    player.messages.console.error("Usage: cs2 <scriptId> [intOrStringArgs...]");
    return;
  }
  const parsedArgs: (number | string)[] = args.slice(1).map((token) => parseIntArg(token) ?? token);
  player.interfaces.runClientScript(scriptId, parsedArgs);
  player.messages.console.print(`Sent RUNCLIENTSCRIPT ${scriptId} (${parsedArgs.length} arg(s)).`);
}

/** Registers player/UI mutation commands ({@code setstat}, {@code master}, {@code varp}, {@code varbit}, {@code varc}, {@code runenergy}, {@code ifopen}, {@code ifclose}, {@code cs2}, {@code triggers}). */
export function registerPlayerStateCommands(content: ContentRegistrar): void {
  content.onCommand(
    {
      name: "setstat",
      aliases: ["advancestat"],
      category: "player",
      minRights: STAFF_RIGHTS.JAGEX_MOD,
      usage: "setstat <skill|all> <1..99>",
      summary: "Set one or all skills to the given level (recalculates combat level).",
    },
    executeSetStat,
  );

  content.onCommand(
    {
      name: "master",
      category: "player",
      minRights: STAFF_RIGHTS.JAGEX_MOD,
      usage: "master",
      summary: "Set every skill to level 99.",
    },
    ({ player }) => {
      player.setAllSkills(MAX_SKILL_LEVEL);
      player.messages.console.print("Set all skills to 99.");
    },
  );

  content.onCommand(
    {
      name: "varp",
      category: "player",
      minRights: STAFF_RIGHTS.JAGEX_MOD,
      usage: "varp <id> <value>",
      summary: "Set a persistent player varp and transmit it to the client.",
    },
    ({ player, args }) => {
      const id = parseIntArg(args[0]);
      const value = parseIntArg(args[1]);
      if (id === undefined || value === undefined || id < 0) {
        player.messages.console.error("Usage: varp <id> <value>");
        return;
      }
      player.setVarp(id, value);
      player.messages.console.print(`Set varp[${id}] = ${value}.`);
    },
  );

  content.onCommand(
    {
      name: "varbit",
      category: "player",
      minRights: STAFF_RIGHTS.JAGEX_MOD,
      usage: "varbit <id> <value>",
      summary: "Set a persistent player varbit and transmit it to the client.",
    },
    ({ player, args }) => {
      const id = parseIntArg(args[0]);
      const value = parseIntArg(args[1]);
      if (id === undefined || value === undefined || id < 0) {
        player.messages.console.error("Usage: varbit <id> <value>");
        return;
      }
      player.setVarbit(id, value);
      player.messages.console.print(`Set varbit[${id}] = ${value}.`);
    },
  );

  content.onCommand(
    {
      name: "varc",
      category: "player",
      minRights: STAFF_RIGHTS.JAGEX_MOD,
      usage: "varc <id> <value>",
      summary: "Send VARC_SMALL or VARC_LARGE to update a client variable.",
    },
    ({ player, args }) => {
      const id = parseIntArg(args[0]);
      const value = parseIntArg(args[1]);
      if (id === undefined || value === undefined || id < 0) {
        player.messages.console.error("Usage: varc <id> <value>");
        return;
      }
      player.setVarc(id, value);
      player.messages.console.print(`Sent varc[${id}] = ${value}.`);
    },
  );

  content.onCommand(
    {
      name: "runenergy",
      aliases: ["energy"],
      category: "player",
      minRights: STAFF_RIGHTS.JAGEX_MOD,
      usage: "runenergy <0..100>",
      summary: "Set run energy percentage.",
    },
    ({ player, args }) => {
      const value = parseIntArg(args[0]);
      if (value === undefined || value < 0 || value > 100) {
        player.messages.console.error("Usage: runenergy <0..100>");
        return;
      }
      player.setRunEnergy(value);
      player.messages.console.print(`Run energy set to ${value}%.`);
    },
  );

  content.onCommand(
    {
      name: "ifopen",
      aliases: ["inter"],
      category: "player",
      minRights: STAFF_RIGHTS.JAGEX_MOD,
      usage: "ifopen <interfaceId>",
      summary: "Mount an Archive 3 interface into the primary modal slot.",
    },
    ({ player, args }) => {
      const id = parseIntArg(args[0]);
      if (id === undefined || id < 0 || id > 65_535) {
        player.messages.console.error("Usage: ifopen <interfaceId>");
        return;
      }
      player.openInterface(id, true);
      player.messages.console.print(`Opened modal interface ${id}.`);
    },
  );

  content.onCommand(
    {
      name: "ifclose",
      category: "player",
      minRights: STAFF_RIGHTS.JAGEX_MOD,
      usage: "ifclose",
      summary: "Close the primary modal interface slot.",
    },
    ({ player }) => {
      player.closeInterfaces(true);
      player.messages.console.print("Closed modal interface slot.");
    },
  );

  content.onCommand(
    {
      name: "cs2",
      category: "player",
      minRights: STAFF_RIGHTS.JAGEX_MOD,
      usage: "cs2 <scriptId> [args...]",
      summary: "Invoke a CS2 script via RUNCLIENTSCRIPT (27).",
    },
    executeCs2,
  );

  content.onCommand(
    {
      name: "triggers",
      category: "player",
      minRights: STAFF_RIGHTS.JAGEX_MOD,
      usage: "triggers <ifId> <compId> <maskHex>",
      summary: "Send DEBUG_SERVER_TRIGGERS (88) mask for WIP CS2 inspection.",
    },
    ({ player, args }) => {
      const ifId = parseIntArg(args[0]);
      const compId = parseIntArg(args[1]);
      const mask = parseHexOrInt(args[2]);
      if (ifId === undefined || compId === undefined || mask === undefined) {
        player.messages.console.error("Usage: triggers <ifId> <compId> <maskHex>");
        return;
      }
      player.interfaces.sendDebugTriggers(ifId, compId, compId, mask);
      player.messages.console.print(
        `Sent DEBUG_SERVER_TRIGGERS for ${ifId}:${compId} = 0x${mask.toString(16)}.`,
      );
    },
  );
}
