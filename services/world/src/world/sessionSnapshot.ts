import { PLAYER_SNAPSHOT_SCHEMA_VERSION } from "@open592/protocol";
import type { PlayerSnapshot } from "@open592/protocol";

import { VARP_RUN_MODE } from "./gameframe.ts";
import type { LoginInfoBlockOptions } from "./packets.ts";
import type { PlayerEntity } from "./playerAppearance.ts";
import type { PlayerProfile } from "./playerProfile.ts";
import type { LivePlayerState } from "./sessionState.ts";

/** Captures an immutable {@link PlayerSnapshot} from a live entity and session state for persistence. */
export function buildPlayerSnapshot(
  player: PlayerEntity,
  state: Pick<LivePlayerState, "skills" | "varps" | "varbits" | "runEnergy" | "weight">,
  runMode: boolean,
): PlayerSnapshot {
  const varps = new Map<number, number>([...state.varps, [VARP_RUN_MODE, runMode ? 1 : 0]]);
  const colours: readonly [number, number, number, number, number] = [
    player.appearance.colours[0],
    player.appearance.colours[1],
    player.appearance.colours[2],
    player.appearance.colours[3],
    player.appearance.colours[4],
  ];
  return {
    schemaVersion: PLAYER_SNAPSHOT_SCHEMA_VERSION,
    x: player.x,
    z: player.z,
    plane: player.plane,
    appearance: {
      female: player.appearance.female,
      bas: player.appearance.bas,
      body: [...player.appearance.body.entries()],
      colours,
    },
    skills: state.skills.map((skill) => ({ ...skill })),
    runEnergy: state.runEnergy,
    weight: state.weight,
    varps: [...varps.entries()],
    varbits: [...state.varbits.entries()],
  };
}

/** Projects {@link PlayerProfile} account flags and world type into {@link LoginInfoBlockOptions}. */
export function buildLoginInfoOptions(
  profile: PlayerProfile,
  isMembersWorld: boolean,
): LoginInfoBlockOptions {
  return {
    rights: profile.rights,
    playerModLevel: profile.playerModLevel ?? 0,
    isQuickChatRestricted: profile.isQuickChatRestricted ?? false,
    isQuickChatOverride: profile.isQuickChatOverride ?? false,
    isUnder13: profile.isUnder13 ?? false,
    isChatMuted: profile.isChatMuted ?? false,
    isMembersAccount: profile.member,
    isMembersWorld,
  };
}
