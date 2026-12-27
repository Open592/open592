/** Compile-time verified Archive 20 animation sequence symbol names backed by {@code data/ids/anims.yaml}. */
export const ANIM_SYMBOL = {
  teleport_tablet_break: "teleport_tablet_break",
  teleport_tablet_shrink: "teleport_tablet_shrink",
  teleport_tablet_arrive: "teleport_tablet_arrive",
  teleport_standard_depart: "teleport_standard_depart",
  teleport_standard_arrive: "teleport_standard_arrive",
  teleport_ancient_depart: "teleport_ancient_depart",
  teleport_lunar_depart: "teleport_lunar_depart",
} as const;

/** Typed union of canonical Archive 20 animation sequence symbol names. */
export type AnimSymbol = (typeof ANIM_SYMBOL)[keyof typeof ANIM_SYMBOL];

/** Compile-time verified Archive 21 spot-animation symbol names backed by {@code data/ids/spotanims.yaml}. */
export const SPOTANIM_SYMBOL = {
  teleport_tablet_glow: "teleport_tablet_glow",
  teleport_standard_depart: "teleport_standard_depart",
  teleport_standard_arrive: "teleport_standard_arrive",
  teleport_ancient_depart: "teleport_ancient_depart",
  teleport_lunar_depart: "teleport_lunar_depart",
} as const;

/** Typed union of canonical Archive 21 spot-animation symbol names. */
export type SpotAnimSymbol = (typeof SPOTANIM_SYMBOL)[keyof typeof SPOTANIM_SYMBOL];

/** Compile-time verified Archive 4 synth sound symbol names backed by {@code data/ids/sounds.yaml}. */
export const SOUND_SYMBOL = {
  teleport_tablet_break: "teleport_tablet_break",
  teleport_standard: "teleport_standard",
} as const;

/** Typed union of canonical Archive 4 synth sound symbol names. */
export type SoundSymbol = (typeof SOUND_SYMBOL)[keyof typeof SOUND_SYMBOL];

/** Compile-time verified canonical world landmark names backed by {@code data/locations.yaml}. */
export const LANDMARK_SYMBOL = {
  lumbridge: "lumbridge",
  varrock: "varrock",
  grand_exchange: "grand_exchange",
  falador: "falador",
  edgeville: "edgeville",
  draynor: "draynor",
  al_kharid: "al_kharid",
  camelot: "camelot",
  ardougne: "ardougne",
  yanille: "yanille",
  burthorpe: "burthorpe",
} as const;

/** Typed union of canonical world landmark symbol names. */
export type LandmarkSymbol = (typeof LANDMARK_SYMBOL)[keyof typeof LANDMARK_SYMBOL];
