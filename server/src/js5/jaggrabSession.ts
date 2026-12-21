import fs from "node:fs";
import type { Socket } from "node:net";
import path from "node:path";

import type { Logger } from "@open592/logging";

import { prepareAssetFile } from "../http/gameAssets.ts";
import type { SocketByteStream } from "../runtime/byteStream.ts";

const JAGGRAB_DELIMITER = new Uint8Array([0x0a, 0x0a]);
const JAGGRAB_MAX_REQUEST_BYTES = 512;
const JAGGRAB_PREFIX = "JAGGRAB ";

/** Handles a revision-592 JAGGRAB fallback asset fetch after service byte 17. */
export async function serveJaggrabConnection(
  stream: SocketByteStream,
  socket: Socket,
  clientFilesDir: string,
  logger: Logger,
): Promise<void> {
  const raw = await stream.readUntil(JAGGRAB_DELIMITER, JAGGRAB_MAX_REQUEST_BYTES);
  const line = Buffer.from(raw.buffer, raw.byteOffset, raw.byteLength).toString("ascii").trim();

  if (!line.startsWith(JAGGRAB_PREFIX)) {
    logger.warn("jaggrab.malformed", "Rejected malformed JAGGRAB request.", { line });
    socket.end();
    return;
  }

  const requestedPath = line.slice(JAGGRAB_PREFIX.length).trim();
  const fileName = path.posix.basename(requestedPath);
  const rootDir = path.resolve(clientFilesDir);
  const fullPath = path.resolve(rootDir, fileName);

  if (
    fileName.length === 0 ||
    path.dirname(fullPath) !== rootDir ||
    !fs.existsSync(fullPath) ||
    !fs.statSync(fullPath).isFile()
  ) {
    logger.warn("jaggrab.not_found", "Requested JAGGRAB asset not found.", {
      asset: fileName,
    });
    socket.end();
    return;
  }

  const prepared = prepareAssetFile(fullPath, fileName);
  socket.end(prepared.bytes);
  logger.info("jaggrab.served", "Served asset via JAGGRAB.", {
    asset: fileName,
    bytes: prepared.bytes.length,
    mode: prepared.mode,
  });
}
