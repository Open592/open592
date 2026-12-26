import type { Logger } from "@open592/logging";
import type { ClientCheatPacket } from "@open592/protocol";

import type { PlayerEntity } from "../playerAppearance.ts";
import { findClientPrefixTrap, parseCommandInput } from "./parsing.ts";
import type { DevCommand, DevCommandCategory, DevCommandContext } from "./types.ts";

const CATEGORY_ORDER: Readonly<Record<DevCommandCategory, number>> = {
  help: 0,
  navigation: 1,
  diagnostics: 2,
  player: 3,
};

function assertValidTrigger(trigger: string): string {
  const normalized = trigger.trim().toLowerCase();
  if (normalized.length === 0 || /\s/u.test(normalized)) {
    throw new Error(`Invalid dev command trigger "${trigger}"`);
  }
  const trap = findClientPrefixTrap(normalized);
  if (trap !== undefined) {
    throw new Error(
      `Dev command "${normalized}" collides with client startsWith("${trap}") trap in ClientConsole`,
    );
  }
  return normalized;
}

/** Registry and single-path RBAC dispatcher for server-side revision-592 developer commands. */
export class DevCommandRegistry {
  readonly #commands = new Map<string, DevCommand>();
  readonly #aliases = new Map<string, DevCommand>();

  /** Registers {@code command} and all aliases, rejecting duplicates and client {@code startsWith} prefix traps. */
  register(command: DevCommand): this {
    const primary = assertValidTrigger(command.name);
    if (this.#commands.has(primary) || this.#aliases.has(primary)) {
      throw new Error(`Duplicate dev command trigger "${primary}"`);
    }
    const aliasTriggers: string[] = [];
    for (const rawAlias of command.aliases ?? []) {
      const alias = assertValidTrigger(rawAlias);
      if (
        alias === primary ||
        this.#commands.has(alias) ||
        this.#aliases.has(alias) ||
        aliasTriggers.includes(alias)
      ) {
        throw new Error(`Duplicate dev command alias "${alias}"`);
      }
      aliasTriggers.push(alias);
    }
    this.#commands.set(primary, command);
    this.#aliases.set(primary, command);
    for (const alias of aliasTriggers) {
      this.#aliases.set(alias, command);
    }
    return this;
  }

  /** Looks up a registered command by canonical name or alias. */
  find(name: string): DevCommand | undefined {
    return this.#aliases.get(name.trim().toLowerCase());
  }

  /** Returns all registered commands the given {@code player} has sufficient rights to invoke. */
  listFor(player: PlayerEntity): readonly DevCommand[] {
    return [...this.#commands.values()]
      .filter((cmd) => player.hasRights(cmd.minRights))
      .toSorted((a, b) => {
        const catDiff = CATEGORY_ORDER[a.category] - CATEGORY_ORDER[b.category];
        return catDiff === 0 ? a.name.localeCompare(b.name) : catDiff;
      });
  }

  /** Validates privileges and dispatches a decoded {@link ClientCheatPacket} against registered commands. */
  dispatch(ctx: DevCommandContext, packet: ClientCheatPacket, logger: Logger): boolean {
    const parsed = parseCommandInput(packet.raw);
    if (parsed.command.length === 0) {
      return false;
    }
    if (packet.raw.trim().toLowerCase().startsWith("fps ")) {
      return false;
    }
    const command = this.#aliases.get(parsed.command);
    if (command === undefined) {
      if (ctx.player.isJagexMod()) {
        ctx.output.error(
          `Unknown command '${parsed.command}'. Type 'help' for available server commands.`,
        );
      }
      return false;
    }
    if (!ctx.player.hasRights(command.minRights)) {
      logger.warn("dev.command.denied", "Rejected privileged developer command.", {
        command: command.name,
        player_index: ctx.player.index,
        rights: ctx.player.privileges.rights,
        required_rights: command.minRights,
      });
      return false;
    }
    try {
      command.execute(ctx, parsed.args);
      logger.info("dev.command.executed", "Executed server developer command.", {
        command: command.name,
        player_index: ctx.player.index,
        from_shortcut: packet.fromShortcut,
        arg_count: parsed.args.length,
      });
      return true;
    } catch (error) {
      logger.error(
        "dev.command.error",
        "Server developer command threw an unexpected error.",
        error,
        { command: command.name, player_index: ctx.player.index },
      );
      ctx.output.error(`Command '${command.name}' failed.`);
      return false;
    }
  }
}
