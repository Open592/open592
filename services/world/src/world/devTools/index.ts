import { createDiagnosticCommands } from "./commands/diagnostics.ts";
import { createHelpCommands } from "./commands/help.ts";
import { createNavigationCommands } from "./commands/navigation.ts";
import { createPlayerStateCommands } from "./commands/playerState.ts";
import { DevCommandRegistry } from "./registry.ts";

export {
  CLIENT_PREFIX_TRAPS,
  findClientPrefixTrap,
  parseCommandInput,
  parseTeleportTarget,
} from "./parsing.ts";
export type { ParsedCommandInput, ParsedTeleportTarget } from "./parsing.ts";
export { DevCommandRegistry } from "./registry.ts";
export type { DevCommand, DevCommandCategory, DevCommandContext } from "./types.ts";

/** Creates a {@link DevCommandRegistry} preloaded with all built-in Open592 server developer commands. */
export function createDefaultDevCommandRegistry(): DevCommandRegistry {
  const registry = new DevCommandRegistry();
  for (const cmd of [
    ...createHelpCommands(),
    ...createNavigationCommands(),
    ...createDiagnosticCommands(),
    ...createPlayerStateCommands(),
  ]) {
    registry.register(cmd);
  }
  return registry;
}
