import type { Socket } from "node:net";

import type { CoordinatorClient } from "@open592/coordinator-api";
import type { Logger } from "@open592/logging";
import { PacketBuffer, WORLD_FLAGS, encodeWorldListResponse } from "@open592/protocol";

import type { SocketByteStream } from "../runtime/byteStream.ts";

/** Parameters describing a single static world entry advertised on service 23. */
export interface WorldListEntry {
  /** World identifier matching {@code param=worldid} in {@code jav_config.ws}. */
  readonly worldId: number;
  /** Hostname or IP address the client connects to for world login. */
  readonly host: string;
  /** Current number of online players in the world. */
  readonly playerCount: number;
  /** Whether the world advertises members content. */
  readonly member: boolean;
}

/** Encodes a single-world revision-592 service-23 response using the shared protocol encoder. */
export function buildWorldListResponse(entry: WorldListEntry): Uint8Array {
  return encodeWorldListResponse(
    {
      checksum: 1,
      worlds: [
        {
          metadata: {
            worldId: entry.worldId,
            instanceId: `world-${entry.worldId}`,
            publicHost: entry.host,
            location: { flagId: 77, name: "United States" },
            flags: entry.member ? WORLD_FLAGS.MEMBERS : WORLD_FLAGS.NONE,
            activity: "-",
            maxPlayers: 2000,
          },
          state: "ONLINE",
          playerCount: entry.playerCount,
        },
      ],
    },
    0,
  );
}

/** Serves a revision-592 service-23 world-list download backed by the live Coordinator directory. */
export async function serveWorldListConnection(
  stream: SocketByteStream,
  socket: Socket,
  coordinator: CoordinatorClient,
  logger: Logger,
): Promise<void> {
  const versionBytes = await stream.readExact(4);
  const clientChecksum = new PacketBuffer(versionBytes).g4();
  const snapshot = await coordinator.listWorlds(clientChecksum);
  const response = encodeWorldListResponse(snapshot, clientChecksum);
  socket.end(response);
  logger.debug("login.world_list", "Served revision-592 world list from Coordinator.", {
    client_checksum: clientChecksum,
    directory_checksum: snapshot.checksum,
    worlds: snapshot.worlds.length,
    bytes: response.length,
  });
}
