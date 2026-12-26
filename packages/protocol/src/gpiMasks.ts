/** GPI extended-update mask bit definitions verified against revision-592 {@code PlayerInfo.decodePlayerUpdateMask}. */
export const GPI_MASKS = {
  MOVE_TYPE: 0x1,
  CONTINUATION_BYTE2: 0x4,
  ANIM: 0x8,
  APPEARANCE: 0x20,
  FACE_DIRECTION: 0x40,
  TEMP_MOVE_TYPE: 0x200,
  SAY: 0x400,
  SPOTANIM_1: 0x1000,
  CONTINUATION_BYTE3: 0x2000,
  SPOTANIM_2: 0x40000,
} as const;

/** Exact wire order in which the 592 client decodes GPI extended-update sections. */
export const GPI_MASK_ORDER: readonly number[] = [
  0x40, 0x400, 0x8000, 0x800, 0x10000, 0x40000, 0x1, 0x2, 0x80, 0x1000, 0x8, 0x20000, 0x200, 0x10,
  0x4000, 0x20, 0x100,
];
