import { LUMBRIDGE_SPAWN, MAX_SKILL_LEVEL, SKILL_NAMES, xpForLevel } from "@open592/protocol";
import type { SkillStat } from "@open592/protocol";

import { createDefaultMaleAppearance } from "./playerAppearance.ts";
import type { PlayerAppearance } from "./playerAppearance.ts";

export { LUMBRIDGE_SPAWN, MAX_SKILL_LEVEL, SKILL_NAMES, xpForLevel };
export type { SkillStat };

/** Account state loaded for an entering player session. */
export interface PlayerProfile {
  /** Login username. */
  readonly username: string;
  /** Whether the account has members privileges. */
  readonly member: boolean;
  /** Staff rights level (0 player, 1 mod, 2 admin). */
  readonly rights: number;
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
