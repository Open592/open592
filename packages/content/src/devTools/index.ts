import type { ContentModule } from "@open592/engine";

import { loadLocationsFromDataDir } from "../data/yamlLoader.ts";
import type { LocationRegistry } from "../data/yamlLoader.ts";
import { registerDiagnosticCommands } from "./commands/diagnostics.ts";
import { registerHelpCommands } from "./commands/help.ts";
import { registerNavigationCommands } from "./commands/navigation.ts";
import { registerPlayerStateCommands } from "./commands/playerState.ts";
import { findClientPrefixTrap } from "./parsing.ts";

export {
  CLIENT_PREFIX_TRAPS,
  findClientPrefixTrap,
  parseCommandInput,
  parseTeleportTarget,
} from "./parsing.ts";
export type { ParsedCommandInput, ParsedTeleportTarget } from "./parsing.ts";

/** Validates that a server command trigger does not collide with client {@code startsWith} prefix traps. */
export function assertNoClientPrefixTrap(trigger: string): void {
  const trap = findClientPrefixTrap(trigger);
  if (trap !== undefined) {
    throw new Error(
      `Command "${trigger}" collides with client startsWith("${trap}") trap in ClientConsole`,
    );
  }
}

/** Built-in Open592 developer tools {@link ContentModule} registering all server console commands. */
export function createDevToolsModule(
  locations: LocationRegistry = loadLocationsFromDataDir(),
): ContentModule {
  return {
    id: "open592.dev-tools",
    register(content): void {
      content.addCommandTriggerValidator(assertNoClientPrefixTrap);
      content.addIgnoredCommandPrefix("fps ");
      registerHelpCommands(content);
      registerNavigationCommands(content, locations);
      registerDiagnosticCommands(content);
      registerPlayerStateCommands(content);
    },
  };
}
