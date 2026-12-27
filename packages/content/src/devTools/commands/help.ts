import type { CommandEvent, ContentRegistrar } from "@open592/engine";
import { STAFF_RIGHTS } from "@open592/protocol";

const CLIENT_BUILTIN_ROWS: readonly (readonly [string, string])[] = [
  ["fpson / fpsoff / fps <n>", "Toggle perf HUD or set non-LIVE target FPS"],
  ["renderprofile (rp) / profilecpu", "Toggle poly/model/entity HUD or SafeMode CPU bench"],
  ["cpuusage <0..4> / mc <1..4>", "Set CPU throttle tier or multi-core render threads"],
  ["systemmem / heap / gc / compact", "Inspect physical/JVM memory or force 10x GC"],
  [
    "cachespace / resetcache / resetminimap",
    "Inspect LRU caches or purge cached definitions/minimap",
  ],
  ["wm1 / wm2 / wm3 / tk0..tk3", "Switch Fixed/Resizable/Fullscreen or Safe/GL/sw3d/D3D"],
  ["ot / gb / shadows <0..2> / textures / bloom", "Toggle rendering options and rebuild map"],
  [
    "setba <n> / setparticles <n> / texsize <n>",
    "Set build area, particle tier, or max texture size",
  ],
  [
    "rect_debug <0..3> / qa_op_test / clipcomponents",
    "Dirty-rect overlay, hidden UI ops, component scissor",
  ],
  [
    "showcolmap / hidecolmap / showocc / wallocc",
    "Minimap Tier-3 collision & occlusion visualizers",
  ],
  [
    "tween / nonpcs / shiftclick / cleartext / cls",
    "Anim tweening, hide NPCs, Shift+Click, clear text/log",
  ],
  ["getcgcoord / getheight / getcamerapos", "Print local coord, tile height, or camera pos/look"],
  [
    "clientdrop / clientjs5drop / serverjs5drop / breakcon",
    "Inject game/JS5 socket drops or 5s outage",
  ],
  [
    "savevarcs / scramblevarcs / getclientvarp[bit] <id>",
    "Save/fuzz persistent varcs or read client varp/varbit",
  ],
  [
    "Ctrl+Shift+Click / Map Ctrl+Click / Ctrl+Shift+Wheel",
    "Instant JMod tile, world-map, and plane teleport",
  ],
  [
    "PageUp / PageDown / Ctrl+C / Ctrl+V",
    "Console history, copy full log, single/multi-line paste",
  ],
];

function showCommandDetails(event: CommandEvent, query: string): void {
  const { player, world } = event;
  const output = player.messages.console;
  const lower = query.toLowerCase();
  if (lower === "client") {
    output.table(["Client Built-In / Shortcut", "Behavior"], CLIENT_BUILTIN_ROWS);
    return;
  }
  const exact = world.commands.find(lower);
  if (exact !== undefined && player.hasRights(exact.minRights)) {
    const aliasText =
      exact.aliases !== undefined && exact.aliases.length > 0
        ? ` (aliases: ${exact.aliases.join(", ")})`
        : "";
    output.print(`${exact.name}${aliasText} [${exact.category}]`);
    output.print(`Usage: ${exact.usage}`);
    output.print(exact.summary);
    return;
  }
  const byCategory = world.commands.listFor(player).filter((cmd) => cmd.category === lower);
  if (byCategory.length > 0) {
    output.table(
      ["Command", "Usage", "Summary"],
      byCategory.map((cmd) => [cmd.name, cmd.usage, cmd.summary]),
    );
    return;
  }
  output.error(`No help topic found for '${query}'. Try 'help' or 'help client'.`);
}

/** Registers the built-in {@code help} / {@code --help} / {@code ?} and {@code help client} command. */
export function registerHelpCommands(content: ContentRegistrar): void {
  content.onCommand(
    {
      name: "help",
      aliases: ["--help", "?", "commands"],
      category: "help",
      minRights: STAFF_RIGHTS.JAGEX_MOD,
      usage: "help [command|category|client]",
      summary: "List server commands or show built-in client commands ('help client').",
    },
    (event) => {
      const topic = event.args[0];
      if (topic !== undefined) {
        showCommandDetails(event, topic);
        return;
      }
      const commands = event.world.commands.listFor(event.player);
      event.player.messages.console.table(
        ["Command", "Usage", "Summary"],
        commands.map((cmd) => [cmd.name, cmd.usage, cmd.summary]),
      );
      event.player.messages.console.print(
        "Tip: Run 'help client' for all 63 built-in client commands & shortcuts.",
      );
    },
  );
}
