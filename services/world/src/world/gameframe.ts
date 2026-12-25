/** Supported client display-mode gameframe styles. */
export type FrameStyle = "fixed" | "resizable";

/** Sub-interface placement inside a parent interface component slot. */
export interface SubInterfacePlacement {
  /** Parent interface id (gameframe or container such as chatframe 752). */
  readonly parent: number;
  /** Component index within {@link parent}. */
  readonly component: number;
  /** Sub-interface id opened into the slot. */
  readonly interfaceId: number;
  /** Human-readable slot label for diagnostics. */
  readonly label: string;
}

/** Deferred {@code IF_SETHIDE} panel state override applied during gameframe reconciliation. */
export interface PanelHideRule {
  /** Interface containing the target component. */
  readonly interfaceId: number;
  /** Component index to show or hide. */
  readonly component: number;
  /** True to hide the component, false to show it. */
  readonly hidden: boolean;
}

/** Login-time CS2 clientscript trigger invoked after opening gameframe sub-interfaces. */
export interface LoginScriptEntry {
  /** Archive 12 clientscript id. */
  readonly scriptId: number;
  /** Ordered CS2 arguments. */
  readonly args: readonly (number | string)[];
}

/** Root interface ids for fixed and resizable revision-592 gameframes. */
export const GAMEFRAME_INTERFACES = {
  FIXED: 548,
  RESIZABLE: 746,
  WORLD_MAP: 755,
  GRAPHICS_OPTIONS: 742,
  AUDIO_OPTIONS: 743,
  LOGOUT: 182,
} as const;

/** Default active tab index (Inventory = tab 4). */
export const DEFAULT_ACTIVE_TAB = 4;

/** Client variable storing the active gameframe tab index. */
export const VARC_SELECTED_TAB = 168;

/** Player variable controlling persistent run mode toggle. */
export const VARP_RUN_MODE = 173;

/** Maps client login display mode byte (1 fixed, 2 resizable, 3 fullscreen) to a {@link FrameStyle}. */
export function frameStyleFromDisplayMode(displayMode: number): FrameStyle {
  return displayMode === 1 ? "fixed" : "resizable";
}

const TAB_PANELS: readonly {
  readonly tab: number;
  readonly interfaceId: number;
  readonly label: string;
}[] = [
  { tab: 0, interfaceId: 884, label: "combat" },
  { tab: 1, interfaceId: 320, label: "stats" },
  { tab: 2, interfaceId: 190, label: "quests" },
  { tab: 3, interfaceId: 259, label: "achievements" },
  { tab: 4, interfaceId: 149, label: "inventory" },
  { tab: 5, interfaceId: 387, label: "wornitems" },
  { tab: 6, interfaceId: 271, label: "prayer" },
  { tab: 7, interfaceId: 192, label: "magic" },
  { tab: 8, interfaceId: 891, label: "objectives" },
  { tab: 9, interfaceId: 550, label: "friends" },
  { tab: 10, interfaceId: 551, label: "ignore" },
  { tab: 11, interfaceId: 589, label: "clanchat" },
  { tab: 12, interfaceId: 261, label: "options" },
  { tab: 13, interfaceId: 464, label: "emotes" },
  { tab: 14, interfaceId: 187, label: "music" },
  { tab: 15, interfaceId: 34, label: "notes" },
  { tab: 99, interfaceId: GAMEFRAME_INTERFACES.LOGOUT, label: "logout" },
];

const FIXED_TAB_SLOTS: ReadonlyMap<number, number> = new Map<number, number>([
  [0, 152],
  [1, 153],
  [2, 154],
  [3, 155],
  [4, 156],
  [5, 157],
  [6, 158],
  [7, 159],
  [8, 160],
  [9, 161],
  [10, 162],
  [11, 163],
  [12, 164],
  [13, 165],
  [14, 166],
  [15, 167],
  [99, 170],
]);

const RESIZABLE_TAB_SLOTS: ReadonlyMap<number, number> = new Map<number, number>([
  [0, 33],
  [1, 34],
  [2, 35],
  [3, 36],
  [4, 37],
  [5, 38],
  [6, 39],
  [7, 40],
  [8, 41],
  [9, 42],
  [10, 43],
  [11, 44],
  [12, 45],
  [13, 46],
  [14, 47],
  [15, 48],
  [99, 51],
]);

const FIXED_EXTRAS: readonly SubInterfacePlacement[] = [
  { parent: 548, component: 143, interfaceId: 752, label: "chatframe" },
  { parent: 752, component: 9, interfaceId: 137, label: "chatdefault" },
  { parent: 548, component: 12, interfaceId: 745, label: "status-icons" },
  { parent: 548, component: 20, interfaceId: 751, label: "chat-buttons" },
  { parent: 548, component: 134, interfaceId: 748, label: "orb-hitpoints" },
  { parent: 548, component: 136, interfaceId: 749, label: "orb-prayer" },
  { parent: 548, component: 137, interfaceId: 750, label: "orb-energy" },
  { parent: 548, component: 139, interfaceId: 747, label: "orb-summoning" },
];

const RESIZABLE_EXTRAS: readonly SubInterfacePlacement[] = [
  { parent: 746, component: 18, interfaceId: 752, label: "chatframe" },
  { parent: 752, component: 9, interfaceId: 137, label: "chatdefault" },
  { parent: 746, component: 11, interfaceId: 745, label: "status-icons" },
  { parent: 746, component: 15, interfaceId: 751, label: "chat-buttons" },
  { parent: 746, component: 169, interfaceId: 748, label: "orb-hitpoints" },
  { parent: 746, component: 170, interfaceId: 749, label: "orb-prayer" },
  { parent: 746, component: 171, interfaceId: 750, label: "orb-energy" },
  { parent: 746, component: 172, interfaceId: 747, label: "orb-summoning" },
];

/** Server-invoked CS2 scripts that initialize the gameframe chrome and minimap orbs. */
export const LOGIN_CLIENTSCRIPTS: readonly LoginScriptEntry[] = [
  { scriptId: 114, args: [] },
  { scriptId: 1364, args: [] },
  { scriptId: 808, args: [] },
  { scriptId: 811, args: [] },
  { scriptId: 2298, args: [] },
  { scriptId: 2304, args: [] },
  { scriptId: 809, args: [] },
  { scriptId: 815, args: [] },
];

/** Packed component arguments passed to {@code clientscript 1369} when opening the world map. */
export const WORLD_MAP_SCRIPT_ARGS: readonly number[] = [
  755 << 16,
  (755 << 16) | 62,
  (755 << 16) | 63,
  (755 << 16) | 69,
  (755 << 16) | 25,
  (755 << 16) | 29,
  (755 << 16) | 31,
  (755 << 16) | 27,
  (755 << 16) | 32,
  755 << 16,
];

/** Returns the top-level interface id for {@code style} (548 fixed, 746 resizable). */
export function rootInterfaceForStyle(style: FrameStyle): number {
  return style === "fixed" ? GAMEFRAME_INTERFACES.FIXED : GAMEFRAME_INTERFACES.RESIZABLE;
}

/** Returns all ordered {@code IF_OPENSUB} placements required to populate {@code style}. */
export function subInterfacesForStyle(style: FrameStyle): readonly SubInterfacePlacement[] {
  const parent = rootInterfaceForStyle(style);
  const tabSlots = style === "fixed" ? FIXED_TAB_SLOTS : RESIZABLE_TAB_SLOTS;
  const extras = style === "fixed" ? FIXED_EXTRAS : RESIZABLE_EXTRAS;
  const placements: SubInterfacePlacement[] = [];

  for (const panel of TAB_PANELS) {
    const component = tabSlots.get(panel.tab);
    if (component !== undefined) {
      placements.push({
        parent,
        component,
        interfaceId: panel.interfaceId,
        label: panel.label,
      });
    }
  }
  for (const extra of extras) {
    placements.push(extra);
  }
  return placements;
}

/** Returns {@code IF_SETHIDE} panel overrides needed for a fresh session in {@code style}. */
export function panelHideRulesForStyle(_style: FrameStyle): readonly PanelHideRule[] {
  return [
    { interfaceId: 891, component: 5, hidden: true },
    { interfaceId: 891, component: 6, hidden: false },
  ];
}
