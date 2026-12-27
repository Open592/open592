import type { ContentModule } from "@open592/engine";

import { loadLocationsFromDataDir } from "./data/yamlLoader.ts";
import type { LocationRegistry } from "./data/yamlLoader.ts";
import { createDevToolsModule } from "./devTools/index.ts";

export { ANIM_SYMBOL, LANDMARK_SYMBOL, SOUND_SYMBOL, SPOTANIM_SYMBOL } from "./data/symbols.ts";
export type { AnimSymbol, LandmarkSymbol, SoundSymbol, SpotAnimSymbol } from "./data/symbols.ts";
export {
  LocationRegistry,
  loadContentData,
  loadLocationsFromDataDir,
  parseIdRegistryYaml,
  parseLocationsYaml,
  populateSymbolsFromDataDir,
  resolveDefaultDataDir,
} from "./data/yamlLoader.ts";
export type { LoadedContentData, NamedLocationEntry } from "./data/yamlLoader.ts";
export {
  CLIENT_PREFIX_TRAPS,
  assertNoClientPrefixTrap,
  createDevToolsModule,
  findClientPrefixTrap,
  parseCommandInput,
  parseTeleportTarget,
} from "./devTools/index.ts";
export type { ParsedCommandInput, ParsedTeleportTarget } from "./devTools/index.ts";
export {
  TELEPORT_PRESENTATIONS,
  performTeleport,
  resolveTeleportStyle,
} from "./magic/teleports.ts";
export type {
  PerformTeleportOptions,
  TeleportPresentation,
  TeleportStyleName,
} from "./magic/teleports.ts";

/** Returns the default built-in {@link ContentModule} suite mounted onto an Open592 game world. */
export function createCoreContentModules(
  locations: LocationRegistry = loadLocationsFromDataDir(),
): readonly ContentModule[] {
  return [createDevToolsModule(locations)];
}
