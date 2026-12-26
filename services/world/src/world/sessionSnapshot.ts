import type { Player } from "@open592/engine";
import type { PlayerSnapshot } from "@open592/protocol";

import type { LoginInfoBlockOptions } from "./packets.ts";
import type { PlayerProfile } from "./playerProfile.ts";

/** Captures an immutable {@link PlayerSnapshot} from a live domain {@link Player} for persistence. */
export function buildPlayerSnapshot(player: Player): PlayerSnapshot {
  return player.captureSnapshot();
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
