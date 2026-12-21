import type { Socket } from "node:net";

import type { Logger } from "@open592/logging";

import { PacketBuffer } from "../engine/packetBuffer.ts";
import type { SocketByteStream } from "../runtime/byteStream.ts";

/** Parameters describing the single local world entry advertised on service 23. */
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

/** Encodes a revision-592 service-23 world-list response matching {@code Static442.method5583}. */
export function buildWorldListResponse(entry: WorldListEntry): Uint8Array {
  const payload = new PacketBuffer(64);
  payload.p1(1);
  payload.p1(1);
  payload.pSmart1Or2(1);
  payload.pSmart1Or2(77);
  payload.pjstr2("United States");
  payload.pSmart1Or2(entry.worldId);
  payload.pSmart1Or2(entry.worldId);
  payload.pSmart1Or2(1);
  payload.pSmart1Or2(0);
  payload.p1(0);
  payload.p4(entry.member ? 1 : 0);
  payload.pjstr2("-");
  payload.pjstr2(entry.host);
  payload.p4(1);
  payload.pSmart1Or2(0);
  payload.p2(entry.playerCount & 0xffff);

  const body = payload.toUint8Array();
  const response = new PacketBuffer(3 + body.length);
  response.p1(0).p2(body.length).pbytes(body);
  return response.toUint8Array();
}

/** Serves a revision-592 world-list download request after service byte 23. */
export async function serveWorldListConnection(
  stream: SocketByteStream,
  socket: Socket,
  entry: WorldListEntry,
  logger: Logger,
): Promise<void> {
  const versionBytes = await stream.readExact(4);
  const clientVersion = new PacketBuffer(versionBytes).g4();
  const response = buildWorldListResponse(entry);
  socket.end(response);
  logger.debug("login.world_list", "Served revision-592 world list.", {
    client_version: clientVersion,
    world_id: entry.worldId,
    players: entry.playerCount,
    bytes: response.length,
  });
}
