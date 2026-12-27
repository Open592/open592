import { decomposeCoord } from "@open592/engine";
import type { CommandEvent, ContentRegistrar, Coord } from "@open592/engine";
import { STAFF_RIGHTS } from "@open592/protocol";

import type { LocationRegistry } from "../../data/yamlLoader.ts";
import {
  TELEPORT_PRESENTATIONS,
  performTeleport,
  resolveTeleportStyle,
} from "../../magic/teleports.ts";
import type { TeleportStyleName } from "../../magic/teleports.ts";
import { parseTeleportTarget } from "../parsing.ts";

function formatLandmarkList(locations: LocationRegistry): string {
  const names = locations.canonicalNames().join(", ");
  const styles = Object.keys(TELEPORT_PRESENTATIONS).join(", ");
  return `Landmarks: ${names}\nStyles: ${styles}`;
}

function resolveTeleInvocation(
  event: CommandEvent,
  locations: LocationRegistry,
): { readonly destination: Coord; readonly style: TeleportStyleName } | undefined {
  const { player, args, fromShortcut } = event;
  const output = player.messages.console;
  const parsedCoord = parseTeleportTarget(args);
  if (parsedCoord !== undefined) {
    const rawStyle = args[parsedCoord.consumedArgs];
    const style = fromShortcut
      ? "instant"
      : rawStyle === undefined
        ? "instant"
        : resolveTeleportStyle(rawStyle);
    if (style === undefined) {
      output.error(
        `Unknown teleport style '${rawStyle ?? ""}'. Valid: ${Object.keys(TELEPORT_PRESENTATIONS).join(", ")}.`,
      );
      return undefined;
    }
    return {
      destination: {
        x: parsedCoord.x,
        z: parsedCoord.z,
        plane: parsedCoord.plane ?? player.plane,
      },
      style,
    };
  }

  const landmark = locations.resolve(args[0]);
  if (landmark === undefined) {
    output.error(
      "Usage: tele <x> <z> [plane] [style] | tele <p,mx,mz,lx,lz> | tele <landmark> [style] | tele list",
    );
    return undefined;
  }
  const rawStyle = args[1];
  const style = rawStyle === undefined ? "instant" : resolveTeleportStyle(rawStyle);
  if (style === undefined) {
    output.error(
      `Unknown teleport style '${rawStyle ?? ""}'. Valid: ${Object.keys(TELEPORT_PRESENTATIONS).join(", ")}.`,
    );
    return undefined;
  }
  return { destination: landmark, style };
}

/** Registers navigation commands ({@code tele}, {@code pos}, {@code up}, {@code down}) backed by {@code locations}. */
export function registerNavigationCommands(
  content: ContentRegistrar,
  locations: LocationRegistry,
): void {
  content.onCommand(
    {
      name: "tele",
      aliases: ["tp"],
      category: "navigation",
      minRights: STAFF_RIGHTS.JAGEX_MOD,
      usage: "tele <x z [p]|p,mx,mz,lx,lz|landmark> [style]",
      summary: "Teleport instantly or with tablet/standard/ancient/lunar animation.",
    },
    (event) => {
      const output = event.player.messages.console;
      if (event.args[0]?.toLowerCase() === "list") {
        output.print(formatLandmarkList(locations));
        return;
      }
      const resolved = resolveTeleInvocation(event, locations);
      if (resolved === undefined) {
        return;
      }
      const ok = performTeleport(event.player, resolved.destination, resolved.style, {
        force: true,
      });
      if (!ok) {
        output.error("Teleport already in progress.");
        return;
      }
      if (!event.fromShortcut) {
        const { x, z, plane } = resolved.destination;
        output.print(`Teleporting (${resolved.style}) to ${x}, ${z}, plane ${plane}.`);
      }
    },
  );

  content.onCommand(
    {
      name: "pos",
      aliases: ["coords"],
      category: "navigation",
      minRights: STAFF_RIGHTS.JAGEX_MOD,
      usage: "pos",
      summary: "Print current absolute, 5-part, map-square, and chunk coordinates.",
    },
    ({ player }) => {
      const parts = decomposeCoord(player.coord);
      player.messages.console.print(
        `Abs: (${player.x}, ${player.z}, ${player.plane}) | 5-part: ${parts.plane},${parts.mapX},${parts.mapZ},${parts.localX},${parts.localZ} | Region: ${parts.regionId}`,
      );
      player.messages.console.print(
        `Chunk: (${player.x >>> 3}, ${player.z >>> 3}) | Local in square: (${parts.localX}, ${parts.localZ})`,
      );
    },
  );

  content.onCommand(
    {
      name: "up",
      category: "navigation",
      minRights: STAFF_RIGHTS.JAGEX_MOD,
      usage: "up",
      summary: "Move up one plane (max 3).",
    },
    ({ player }) => {
      const nextPlane = Math.min(3, player.plane + 1);
      if (nextPlane === player.plane) {
        player.messages.console.print("Already on top plane (3).");
        return;
      }
      performTeleport(player, { x: player.x, z: player.z, plane: nextPlane }, "instant", {
        force: true,
      });
      player.messages.console.print(`Moved to plane ${nextPlane}.`);
    },
  );

  content.onCommand(
    {
      name: "down",
      category: "navigation",
      minRights: STAFF_RIGHTS.JAGEX_MOD,
      usage: "down",
      summary: "Move down one plane (min 0).",
    },
    ({ player }) => {
      const nextPlane = Math.max(0, player.plane - 1);
      if (nextPlane === player.plane) {
        player.messages.console.print("Already on ground plane (0).");
        return;
      }
      performTeleport(player, { x: player.x, z: player.z, plane: nextPlane }, "instant", {
        force: true,
      });
      player.messages.console.print(`Moved to plane ${nextPlane}.`);
    },
  );
}
