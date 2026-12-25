import type { AccountSummary } from "@open592/coordinator-api";
import {
  LUMBRIDGE_SPAWN,
  MAX_SKILL_LEVEL,
  SKILL_NAMES,
  computeCombatLevel,
  xpForLevel,
} from "@open592/protocol";
import type { PlayerSnapshot, SkillStat } from "@open592/protocol";

import { createDefaultMaleAppearance } from "./playerAppearance.ts";
import type { PlayerAppearance } from "./playerAppearance.ts";

export { LUMBRIDGE_SPAWN, MAX_SKILL_LEVEL, SKILL_NAMES, xpForLevel };
export type { SkillStat };

/** Account state loaded for an entering player session. */
export interface PlayerProfile {
  /** Optional persistent UUIDv7 account identifier when backed by the Coordinator. */
  readonly accountId?: string;
  /** Display or login username. */
  readonly username: string;
  /** Whether the account has members privileges. */
  readonly member: boolean;
  /** Staff rights level (0 player, 1 mod, 2 admin). */
  readonly rights: number;
  /** Player moderator tier byte from login info byte 1 (5..9). */
  readonly playerModLevel?: number;
  /** Whether the account is under 13. */
  readonly isUnder13?: boolean;
  /** Whether quickchat restriction is active. */
  readonly isQuickChatRestricted?: boolean;
  /** Whether quickchat restriction is overridden. */
  readonly isQuickChatOverride?: boolean;
  /** Whether free-form chat input is muted. */
  readonly isChatMuted?: boolean;
  /** Spawn absolute X coordinate. */
  readonly spawnX: number;
  /** Spawn absolute Z coordinate. */
  readonly spawnZ: number;
  /** Spawn plane (0..3). */
  readonly spawnPlane: number;
  /** Character visual appearance. */
  readonly appearance: PlayerAppearance;
  /** All 24 initial skill states. */
  readonly skills: readonly SkillStat[];
  /** Starting run energy percentage (0..100). */
  readonly runEnergy: number;
  /** Starting carried weight in kilograms. */
  readonly weight: number;
  /** Initial player variables (varp id -> value). */
  readonly varps: ReadonlyMap<number, number>;
  /** Initial player varbits (varbit id -> value). */
  readonly varbits: ReadonlyMap<number, number>;
  /** Welcome messages sent to the chatbox on login. */
  readonly welcomeMessages: readonly string[];
}

/** Creates a fresh Lumbridge player profile for {@code username}. */
export function createDefaultProfile(username: string): PlayerProfile {
  const cleanName = username.trim().length > 0 ? username.trim() : "Player";
  const skills: SkillStat[] = SKILL_NAMES.map((skillName, index) => {
    const level = skillName === "hitpoints" ? 10 : 1;
    return { id: index, level, experience: xpForLevel(level) };
  });
  return {
    username: cleanName,
    member: true,
    rights: 0,
    spawnX: LUMBRIDGE_SPAWN.x,
    spawnZ: LUMBRIDGE_SPAWN.z,
    spawnPlane: LUMBRIDGE_SPAWN.plane,
    appearance: createDefaultMaleAppearance(cleanName, 3),
    skills,
    runEnergy: 100,
    weight: 0,
    varps: new Map<number, number>([[173, 0]]),
    varbits: new Map<number, number>([[4280, 1]]),
    welcomeMessages: ["Welcome to RuneScape."],
  };
}

/** Converts Coordinator {@link AccountSummary} and {@link PlayerSnapshot} into a live {@link PlayerProfile}. */
export function profileFromCoordinatorSession(
  account: AccountSummary,
  snapshot: PlayerSnapshot,
): PlayerProfile {
  const body = new Map<number, number>();
  for (const [slot, kit] of snapshot.appearance.body) {
    body.set(slot, kit);
  }
  const varps = new Map<number, number>();
  for (const [varpId, value] of snapshot.varps) {
    varps.set(varpId, value);
  }
  const varbits = new Map<number, number>();
  for (const [varbitId, value] of snapshot.varbits) {
    varbits.set(varbitId, value);
  }

  return {
    accountId: account.accountId,
    username: account.displayName,
    member: account.isMembersAccount,
    rights: account.rights,
    playerModLevel: account.playerModLevel,
    isUnder13: account.isUnder13,
    isQuickChatRestricted: account.isQuickChatRestricted,
    isQuickChatOverride: account.isQuickChatOverride,
    isChatMuted: account.isChatMuted,
    spawnX: snapshot.x,
    spawnZ: snapshot.z,
    spawnPlane: snapshot.plane,
    appearance: {
      name: account.displayName,
      female: snapshot.appearance.female,
      combatLevel: computeCombatLevel(snapshot.skills),
      bas: snapshot.appearance.bas,
      body,
      colours: snapshot.appearance.colours,
    },
    skills: snapshot.skills,
    runEnergy: snapshot.runEnergy,
    weight: snapshot.weight,
    varps,
    varbits,
    welcomeMessages: ["Welcome to RuneScape."],
  };
}
