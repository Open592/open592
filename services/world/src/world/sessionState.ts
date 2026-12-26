import { MAX_SKILL_LEVEL, SKILL_NAMES, computeCombatLevel, xpForLevel } from "@open592/protocol";
import type { ServerPacket, SkillStat } from "@open592/protocol";

import { buildUpdateRunEnergy, buildUpdateStat, buildVarbit, buildVarp } from "./packets.ts";
import type { PlayerEntity } from "./playerAppearance.ts";
import type { PlayerProfile } from "./playerProfile.ts";

/** Mutable live session state for skills, varps, varbits, run energy, and weight synced to snapshots. */
export class LivePlayerState {
  readonly #skills: SkillStat[];
  readonly #varps: Map<number, number>;
  readonly #varbits: Map<number, number>;
  #runEnergy: number;
  readonly #weight: number;

  /** Clones initial persistent values from {@code profile}. */
  constructor(profile: PlayerProfile) {
    this.#skills = profile.skills.map((skill) => ({ ...skill }));
    this.#varps = new Map<number, number>(profile.varps);
    this.#varbits = new Map<number, number>(profile.varbits);
    this.#runEnergy = profile.runEnergy;
    this.#weight = profile.weight;
  }

  /** Current live skill table. */
  get skills(): readonly SkillStat[] {
    return this.#skills;
  }

  /** Current live player variables map. */
  get varps(): ReadonlyMap<number, number> {
    return this.#varps;
  }

  /** Current live player varbits map. */
  get varbits(): ReadonlyMap<number, number> {
    return this.#varbits;
  }

  /** Current run energy percentage (0..100). */
  get runEnergy(): number {
    return this.#runEnergy;
  }

  /** Current carried weight in kilograms. */
  get weight(): number {
    return this.#weight;
  }

  /** Updates a single skill level/XP, refreshes player combat level if changed, and returns {@code UPDATE_STAT}. */
  setSkill(player: PlayerEntity, skillId: number, rawLevel: number, rawXp?: number): ServerPacket {
    const level = Math.max(1, Math.min(MAX_SKILL_LEVEL, Math.trunc(rawLevel)));
    const experience = rawXp === undefined ? xpForLevel(level) : Math.max(0, Math.trunc(rawXp));
    const idx = this.#skills.findIndex((s) => s.id === skillId);
    const updated: SkillStat = { id: skillId, level, experience };
    if (idx >= 0) {
      this.#skills[idx] = updated;
    } else {
      this.#skills.push(updated);
    }
    const nextCombat = computeCombatLevel(this.#skills);
    if (nextCombat !== player.appearance.combatLevel) {
      player.appearance = { ...player.appearance, combatLevel: nextCombat };
      player.pendingAppearance = true;
    }
    return buildUpdateStat(skillId, level, experience);
  }

  /** Updates every skill to {@code level} and returns all {@code UPDATE_STAT} packets. */
  setAllSkills(player: PlayerEntity, rawLevel: number): ServerPacket[] {
    const packets: ServerPacket[] = [];
    for (let id = 0; id < SKILL_NAMES.length; id += 1) {
      packets.push(this.setSkill(player, id, rawLevel));
    }
    return packets;
  }

  /** Updates a persistent player variable and returns {@code VARP_SMALL} or {@code VARP_LARGE}. */
  setVarp(varpId: number, value: number): ServerPacket {
    this.#varps.set(varpId, value);
    return buildVarp(varpId, value);
  }

  /** Updates a persistent player varbit and returns {@code VARBIT_SMALL} or {@code VARBIT_LARGE}. */
  setVarbit(varbitId: number, value: number): ServerPacket {
    this.#varbits.set(varbitId, value);
    return buildVarbit(varbitId, value);
  }

  /** Updates run energy (clamped {@code 0..100}) and returns {@code UPDATE_RUNENERGY}. */
  setRunEnergy(energy: number): ServerPacket {
    this.#runEnergy = Math.max(0, Math.min(100, Math.trunc(energy)));
    return buildUpdateRunEnergy(this.#runEnergy);
  }
}

/** Resolves a skill name or numeric id ({@code 0..23}) to its Archive skill index, or {@code undefined}. */
export function resolveSkillId(raw: string): number | undefined {
  const trimmed = raw.trim().toLowerCase();
  if (/^\d+$/u.test(trimmed)) {
    const id = Number(trimmed);
    return id >= 0 && id < SKILL_NAMES.length ? id : undefined;
  }
  const alias = trimmed === "runecraft" ? "runecrafting" : trimmed;
  const idx = SKILL_NAMES.indexOf(alias);
  return idx >= 0 ? idx : undefined;
}
