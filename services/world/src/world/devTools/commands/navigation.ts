import { STAFF_RIGHTS } from "@open592/protocol";

import {
  TELEPORT_LANDMARKS,
  TELEPORT_STYLES,
  resolveTeleportLandmark,
  resolveTeleportStyle,
} from "../../teleport.ts";
import type { TeleportDestination, TeleportStyle } from "../../teleport.ts";
import { parseTeleportTarget } from "../parsing.ts";
import type { DevCommand, DevCommandContext } from "../types.ts";

function formatLandmarkList(): string {
  const names = [...TELEPORT_LANDMARKS.keys()].join(", ");
  const styles = Object.keys(TELEPORT_STYLES).join(", ");
  return `Landmarks: ${names}\nStyles: ${styles}`;
}

function resolveTeleInvocation(
  ctx: DevCommandContext,
  args: readonly string[],
): { readonly destination: TeleportDestination; readonly style: TeleportStyle } | undefined {
  const parsedCoord = parseTeleportTarget(args);
  if (parsedCoord !== undefined) {
    const rawStyle = args[parsedCoord.consumedArgs];
    const style = ctx.fromShortcut
      ? TELEPORT_STYLES.instant
      : rawStyle === undefined
        ? TELEPORT_STYLES.instant
        : resolveTeleportStyle(rawStyle);
    if (style === undefined) {
      ctx.output.error(
        `Unknown teleport style '${rawStyle ?? ""}'. Valid: ${Object.keys(TELEPORT_STYLES).join(", ")}.`,
      );
      return undefined;
    }
    return {
      destination: {
        x: parsedCoord.x,
        z: parsedCoord.z,
        plane: parsedCoord.plane ?? ctx.player.plane,
      },
      style,
    };
  }

  const landmark = resolveTeleportLandmark(args[0]);
  if (landmark === undefined) {
    ctx.output.error(
      "Usage: tele <x> <z> [plane] [style] | tele <p,mx,mz,lx,lz> | tele <landmark> [style] | tele list",
    );
    return undefined;
  }
  const rawStyle = args[1];
  const style = rawStyle === undefined ? TELEPORT_STYLES.instant : resolveTeleportStyle(rawStyle);
  if (style === undefined) {
    ctx.output.error(
      `Unknown teleport style '${rawStyle ?? ""}'. Valid: ${Object.keys(TELEPORT_STYLES).join(", ")}.`,
    );
    return undefined;
  }
  return { destination: landmark, style };
}

/** Creates navigation commands ({@code tele}, {@code pos}, {@code up}, {@code down}). */
export function createNavigationCommands(): readonly DevCommand[] {
  return [
    {
      name: "tele",
      aliases: ["tp"],
      category: "navigation",
      minRights: STAFF_RIGHTS.JAGEX_MOD,
      usage: "tele <x z [p]|p,mx,mz,lx,lz|landmark> [style]",
      summary: "Teleport instantly or with tablet/standard/ancient/lunar animation.",
      execute(ctx, args): void {
        if (args[0]?.toLowerCase() === "list") {
          ctx.output.print(formatLandmarkList());
          return;
        }
        const resolved = resolveTeleInvocation(ctx, args);
        if (resolved === undefined) {
          return;
        }
        const ok = ctx.session.teleport(resolved.destination, resolved.style);
        if (!ok) {
          ctx.output.error("Teleport already in progress.");
          return;
        }
        if (!ctx.fromShortcut) {
          const { x, z, plane } = resolved.destination;
          ctx.output.print(`Teleporting (${resolved.style.name}) to ${x}, ${z}, plane ${plane}.`);
        }
      },
    },
    {
      name: "pos",
      aliases: ["coords"],
      category: "navigation",
      minRights: STAFF_RIGHTS.JAGEX_MOD,
      usage: "pos",
      summary: "Print current absolute, region, local, and scene coordinates.",
      execute(ctx): void {
        const { x, z, plane } = ctx.player;
        const mapX = x >>> 6;
        const mapZ = z >>> 6;
        const localX = x & 63;
        const localZ = z & 63;
        const regionId = (mapX << 8) | mapZ;
        ctx.output.print(
          `Abs: (${x}, ${z}, ${plane}) | 5-part: ${plane},${mapX},${mapZ},${localX},${localZ} | Region: ${regionId}`,
        );
        ctx.output.print(
          `Scene base: (${ctx.scene.baseX}, ${ctx.scene.baseZ}) | Scene local: (${x - ctx.scene.baseX}, ${z - ctx.scene.baseZ})`,
        );
      },
    },
    {
      name: "up",
      category: "navigation",
      minRights: STAFF_RIGHTS.JAGEX_MOD,
      usage: "up",
      summary: "Move up one plane (max 3).",
      execute(ctx): void {
        const nextPlane = Math.min(3, ctx.player.plane + 1);
        if (nextPlane === ctx.player.plane) {
          ctx.output.print("Already on top plane (3).");
          return;
        }
        ctx.session.teleport({ x: ctx.player.x, z: ctx.player.z, plane: nextPlane });
        ctx.output.print(`Moved to plane ${nextPlane}.`);
      },
    },
    {
      name: "down",
      category: "navigation",
      minRights: STAFF_RIGHTS.JAGEX_MOD,
      usage: "down",
      summary: "Move down one plane (min 0).",
      execute(ctx): void {
        const nextPlane = Math.max(0, ctx.player.plane - 1);
        if (nextPlane === ctx.player.plane) {
          ctx.output.print("Already on ground plane (0).");
          return;
        }
        ctx.session.teleport({ x: ctx.player.x, z: ctx.player.z, plane: nextPlane });
        ctx.output.print(`Moved to plane ${nextPlane}.`);
      },
    },
  ];
}
