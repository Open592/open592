import type { Logger } from "@open592/logging";
import type { ClientCheatPacket, StaffRights } from "@open592/protocol";

import type { PlayerAction } from "./actionQueue.ts";
import type { Player } from "./player.ts";
import type { World } from "./world.ts";

/** Logical grouping shown by command discovery tools such as {@code help}. */
export type CommandCategory = "help" | "navigation" | "diagnostics" | "player" | "content";

/** Minimal, transport-free event handed to every registered command handler. */
export interface CommandEvent {
  /** Invoking domain player (carries privileges, skills, vars, queue, and messenger). */
  readonly player: Player;
  /** Owning simulation world (carries clock, symbols, players, clip lookup, and commands). */
  readonly world: World;
  /** Whitespace-delimited argument tokens following the command trigger. */
  readonly args: readonly string[];
  /** Original untrimmed raw command text received from the client. */
  readonly raw: string;
  /** True when originated from a JMod modifier shortcut (e.g. Ctrl+Shift+Click). */
  readonly fromShortcut: boolean;
}

/** Command handler returning {@code void} or an optional {@link PlayerAction} queued as a normal action. */
export type CommandHandler = (event: CommandEvent) => void | PlayerAction;

/** Declarative metadata describing a registered server command. */
export interface CommandSpec {
  /** Canonical lowercased command trigger. */
  readonly name: string;
  /** Optional lowercased alias triggers. */
  readonly aliases?: readonly string[];
  /** Display category for {@code help} grouping. */
  readonly category: CommandCategory;
  /** Minimum {@link StaffRights} required to execute and discover this command. */
  readonly minRights: StaffRights;
  /** Compact usage syntax displayed in {@code help}. */
  readonly usage: string;
  /** One-line description displayed in {@code help}. */
  readonly summary: string;
}

/** Registered command entry pairing declarative {@link CommandSpec} with its executable handler. */
export interface RegisteredCommand extends CommandSpec {
  /** Handler invoked when an authorized player runs this command. */
  readonly execute: CommandHandler;
}

/** Optional validator invoked at command registration time (e.g. client {@code startsWith} trap guard). */
export type CommandTriggerValidator = (trigger: string) => void;

const CATEGORY_ORDER: Readonly<Record<CommandCategory, number>> = {
  help: 0,
  navigation: 1,
  diagnostics: 2,
  player: 3,
  content: 4,
};

function tokenizeCommand(raw: string): {
  readonly command: string;
  readonly args: readonly string[];
} {
  const trimmed = raw.trim();
  if (trimmed.length === 0) {
    return { command: "", args: [] };
  }
  const tokens = trimmed.split(/\s+/u);
  return { command: (tokens[0] ?? "").toLowerCase(), args: tokens.slice(1) };
}

/** World-scoped RBAC command registry and dispatcher shared by all content modules. */
export class CommandRegistry {
  readonly #commands = new Map<string, RegisteredCommand>();
  readonly #aliases = new Map<string, RegisteredCommand>();
  readonly #validators: CommandTriggerValidator[] = [];
  readonly #ignoredPrefixes: string[] = [];

  /** Adds a startup trigger validator (checked against all existing and future registrations). */
  addTriggerValidator(validator: CommandTriggerValidator): this {
    for (const trigger of this.#aliases.keys()) {
      validator(trigger);
    }
    this.#validators.push(validator);
    return this;
  }

  /** Marks a lowercased command prefix to ignore silently (e.g. client {@code "fps "} fallthrough). */
  addIgnoredPrefix(prefix: string): this {
    this.#ignoredPrefixes.push(prefix.toLowerCase());
    return this;
  }

  /** Registers a command and all aliases, enforcing unique triggers and registered validators. */
  register(spec: CommandSpec, execute: CommandHandler): this {
    const primary = this.#validateTrigger(spec.name);
    if (this.#commands.has(primary) || this.#aliases.has(primary)) {
      throw new Error(`Duplicate command trigger "${primary}"`);
    }
    const aliasTriggers: string[] = [];
    for (const rawAlias of spec.aliases ?? []) {
      const alias = this.#validateTrigger(rawAlias);
      if (
        alias === primary ||
        this.#commands.has(alias) ||
        this.#aliases.has(alias) ||
        aliasTriggers.includes(alias)
      ) {
        throw new Error(`Duplicate command alias "${alias}"`);
      }
      aliasTriggers.push(alias);
    }
    const entry: RegisteredCommand = { ...spec, name: primary, execute };
    this.#commands.set(primary, entry);
    this.#aliases.set(primary, entry);
    for (const alias of aliasTriggers) {
      this.#aliases.set(alias, entry);
    }
    return this;
  }

  /** Looks up a registered command by canonical name or alias. */
  find(name: string): RegisteredCommand | undefined {
    return this.#aliases.get(name.trim().toLowerCase());
  }

  /** Lists all registered commands that {@code player} has sufficient rights to execute. */
  listFor(player: Player): readonly RegisteredCommand[] {
    return [...this.#commands.values()]
      .filter((cmd) => player.hasRights(cmd.minRights))
      .toSorted((a, b) => {
        const catDiff = CATEGORY_ORDER[a.category] - CATEGORY_ORDER[b.category];
        return catDiff === 0 ? a.name.localeCompare(b.name) : catDiff;
      });
  }

  /** Validates RBAC and dispatches a decoded {@link ClientCheatPacket} against {@code world}. */
  dispatch(player: Player, world: World, packet: ClientCheatPacket, logger?: Logger): boolean {
    const trimmedLower = packet.raw.trim().toLowerCase();
    for (const ignored of this.#ignoredPrefixes) {
      if (trimmedLower.startsWith(ignored)) {
        return false;
      }
    }
    const parsed = tokenizeCommand(packet.raw);
    if (parsed.command.length === 0) {
      return false;
    }
    const command = this.#aliases.get(parsed.command);
    if (command === undefined) {
      if (player.isJagexMod()) {
        player.messages.console.error(
          `Unknown command '${parsed.command}'. Type 'help' for available server commands.`,
        );
      }
      return false;
    }
    if (!player.hasRights(command.minRights)) {
      logger?.warn("dev.command.denied", "Rejected privileged command.", {
        command: command.name,
        player_index: player.index,
        rights: player.privileges.rights,
        required_rights: command.minRights,
      });
      return false;
    }
    try {
      const outcome = command.execute({
        player,
        world,
        args: parsed.args,
        raw: packet.raw,
        fromShortcut: packet.fromShortcut,
      });
      if (outcome !== undefined) {
        player.queue.normal(`command:${command.name}`, () => outcome);
      }
      logger?.info("dev.command.executed", "Executed server command.", {
        command: command.name,
        player_index: player.index,
        from_shortcut: packet.fromShortcut,
        arg_count: parsed.args.length,
      });
      return true;
    } catch (error) {
      logger?.error("dev.command.error", "Server command threw an unexpected error.", error, {
        command: command.name,
        player_index: player.index,
      });
      player.messages.console.error(`Command '${command.name}' failed.`);
      return false;
    }
  }

  #validateTrigger(trigger: string): string {
    const normalized = trigger.trim().toLowerCase();
    if (normalized.length === 0 || /\s/u.test(normalized)) {
      throw new Error(`Invalid command trigger "${trigger}"`);
    }
    for (const validator of this.#validators) {
      validator(normalized);
    }
    return normalized;
  }
}
