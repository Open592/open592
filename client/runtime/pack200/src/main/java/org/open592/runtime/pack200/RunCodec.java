package org.open592.runtime.pack200;

import java.io.IOException;

final class RunCodec implements BandCodec {

    private final int k;
    private final BandCodec aCodec;
    private final BandCodec bCodec;

    RunCodec(int k, BandCodec aCodec, BandCodec bCodec) throws IOException {
        if (k <= 0) {
            throw new IOException("RunCodec k must be positive, got: " + k);
        }
        this.k = k;
        this.aCodec = aCodec;
        this.bCodec = bCodec;
    }

    @Override
    public int[] decode(byte[] data, int[] posRef, int count) throws IOException {
        int aCount = Math.min(k, count);
        int bCount = count - aCount;
        int[] firstPart = aCodec.decode(data, posRef, aCount);
        if (bCount == 0) {
            return firstPart;
        }
        int[] secondPart = bCodec.decode(data, posRef, bCount);
        int[] merged = new int[count];
        System.arraycopy(firstPart, 0, merged, 0, aCount);
        System.arraycopy(secondPart, 0, merged, aCount, bCount);
        return merged;
    }
}
