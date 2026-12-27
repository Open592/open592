import { describe, expect, it } from "vitest";

import { MOVE_TYPE, Player, createDefaultMaleAppearance } from "@open592/engine";
import { GPI_MASKS } from "@open592/protocol";

import { PlayerInfoEncoder } from "../src/world/gpi.ts";
import { decodeClientGpiTick } from "./helpers/clientGpiDecoder.ts";
import type { ClientSimState } from "./helpers/clientGpiDecoder.ts";

function createTestPlayer(index = 1): Player {
  return new Player({
    index,
    username: "Dev",
    coord: { x: 3222, z: 3218, plane: 0 },
    appearance: createDefaultMaleAppearance("Dev"),
  });
}

describe("PlayerInfoEncoder GPI wire compatibility with revision-592 PlayerInfo", () => {
  it("encodes short-range 12-bit delta teleports with TEMP_MOVE_TYPE=127", () => {
    const player = createTestPlayer(1);
    const encoder = new PlayerInfoEncoder(1);
    encoder.addPlayer(player);
    encoder.buildLoginBlock();
    encoder.rebase(3168, 3168);

    const clientState: ClientSimState = {
      x: 3222,
      z: 3218,
      plane: 0,
      baseX: 3168,
      baseZ: 3168,
      skipFlag: 0,
    };
    const initial = decodeClientGpiTick(encoder.buildTick(), clientState);
    expect(initial.appearanceLength).toBeGreaterThan(0);

    player.telejump({ x: 3227, z: 3215, plane: 2 });
    const decoded = decodeClientGpiTick(encoder.buildTick(), clientState);
    expect(decoded.x).toBe(3227);
    expect(decoded.z).toBe(3215);
    expect(decoded.plane).toBe(2);
    expect(decoded.movedViaTeleport).toBe(true);
    expect(decoded.tempMoveType).toBe(MOVE_TYPE.TELEPORT);
  });

  it("encodes long-range 30-bit modular delta teleports invariant under REBUILD_NORMAL", () => {
    const player = createTestPlayer(1);
    const encoder = new PlayerInfoEncoder(1);
    encoder.addPlayer(player);
    encoder.buildLoginBlock();
    encoder.rebase(3168, 3168);

    const clientState: ClientSimState = {
      x: 3222,
      z: 3218,
      plane: 0,
      baseX: 3168,
      baseZ: 3168,
      skipFlag: 0,
    };
    decodeClientGpiTick(encoder.buildTick(), clientState);

    player.step = [1, 0];
    player.x += 1;
    player.pendingMoveType = MOVE_TYPE.WALK;
    decodeClientGpiTick(encoder.buildTick(), clientState);
    expect(clientState.x).toBe(3223);

    player.telejump({ x: 3212, z: 3424, plane: 1 });
    encoder.rebase(3160, 3376);
    clientState.baseX = 3160;
    clientState.baseZ = 3376;

    const decoded = decodeClientGpiTick(encoder.buildTick(), clientState);
    expect(decoded.x).toBe(3212);
    expect(decoded.z).toBe(3424);
    expect(decoded.plane).toBe(1);
    expect(decoded.movedViaTeleport).toBe(true);
    expect(decoded.tempMoveType).toBe(MOVE_TYPE.TELEPORT);
  });

  it("encodes ANIM (0x8), FACE_DIRECTION (0x40), SPOTANIM_1 (0x1000), SPOTANIM_2 (0x40000), and SAY in exact client mask order", () => {
    const player = createTestPlayer(1);
    const encoder = new PlayerInfoEncoder(1);
    encoder.addPlayer(player);
    encoder.buildLoginBlock();

    const clientState: ClientSimState = {
      x: 3222,
      z: 3218,
      plane: 0,
      baseX: 3168,
      baseZ: 3168,
      skipFlag: 0,
    };
    decodeClientGpiTick(encoder.buildTick(), clientState);

    player.pendingFaceDirection = 4096;
    player.pendingSay = "Testing 592!";
    player.anim(8939, 5);
    player.spotAnim(1576, { height: 92, delay: 10, rotation: 2, slot: 1 });
    player.spotAnim(1680, { slot: 2 });

    const decoded = decodeClientGpiTick(encoder.buildTick(), clientState);
    expect((decoded.mask & GPI_MASKS.CONTINUATION_BYTE2) !== 0).toBe(true);
    expect((decoded.mask & GPI_MASKS.CONTINUATION_BYTE3) !== 0).toBe(true);
    expect(decoded.faceDirection).toBe(4096);
    expect(decoded.say).toBe("Testing 592!");
    expect(decoded.anim).toEqual({ id: 8939, delay: 5 });
    expect(decoded.spotAnim1).toEqual({ id: 1576, height: 92, delay: 10, rotation: 2 });
    expect(decoded.spotAnim2).toEqual({ id: 1680, height: 0, delay: 0, rotation: 0 });

    player.anim(-1, 0);
    player.spotAnim(-1, { slot: 1 });
    const reset = decodeClientGpiTick(encoder.buildTick(), clientState);
    expect(reset.anim).toEqual({ id: -1, delay: 0 });
    expect(reset.spotAnim1).toEqual({ id: -1, height: 0, delay: 0, rotation: 0 });
  });
});
