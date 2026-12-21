package org.open592.runtime.pack200;

import java.io.IOException;
import java.util.Arrays;

final class PopulationCodec implements BandCodec {

    private static final int[] L_TABLE = {0, 4, 8, 16, 32, 64, 128, 192, 224, 240, 248, 252};

    private final BandCodec fCodec;
    private final BandCodec explicitTCodec;
    private final int tDefL;
    private final BandCodec uCodec;

    PopulationCodec(BandCodec fCodec, BandCodec explicitTCodec, int tDefL, BandCodec uCodec)
            throws IOException {
        if (!(fCodec instanceof BhsdCodec)) {
            throw new IOException("PopulationCodec favored-table codec must be a BHSD codec.");
        }
        if (explicitTCodec == null && (tDefL < 1 || tDefL >= L_TABLE.length)) {
            throw new IOException("Invalid PopulationCodec tDefL index: " + tDefL);
        }
        this.fCodec = fCodec;
        this.explicitTCodec = explicitTCodec;
        this.tDefL = tDefL;
        this.uCodec = uCodec;
    }

    @Override
    public int[] decode(byte[] data, int[] posRef, int count) throws IOException {
        BhsdCodec favoredCodec = (BhsdCodec) fCodec;
        int[] favored = new int[32];
        int k = 0;

        long first = favoredCodec.decodeOneLong(data, posRef, 0L);
        favored[k++] = (int) first;
        long last = first;
        long central = first;

        while (true) {
            long value = favoredCodec.decodeOneLong(data, posRef, last);
            if (value == last || value == central) {
                break;
            }
            if (k == favored.length) {
                if (k > data.length) {
                    throw new IOException("PopulationCodec favored table exceeded stream size.");
                }
                favored = Arrays.copyOf(favored, favored.length * 2);
            }
            favored[k++] = (int) value;
            last = value;
            long absVal = Math.abs(value);
            long absCentral = Math.abs(central);
            if (absVal < absCentral || (absVal == absCentral && value < central)) {
                central = value;
            }
        }

        BandCodec tokenCodec = resolveTokenCodec(k);
        int[] tokens = tokenCodec.decode(data, posRef, count);
        int unfavoredCount = 0;
        for (int token : tokens) {
            if (token == 0) {
                unfavoredCount++;
            } else if (token < 0 || token > k) {
                throw new IOException("PopulationCodec token out of range: " + token
                        + " (favored size " + k + ").");
            }
        }

        int[] unfavored = unfavoredCount > 0
                ? uCodec.decode(data, posRef, unfavoredCount)
                : new int[0];
        int[] result = new int[count];
        int uIdx = 0;
        for (int i = 0; i < count; i++) {
            int token = tokens[i];
            if (token == 0) {
                result[i] = unfavored[uIdx++];
            } else {
                result[i] = favored[token - 1];
            }
        }
        return result;
    }

    private BandCodec resolveTokenCodec(int k) throws IOException {
        if (explicitTCodec != null) {
            return explicitTCodec;
        }
        if (k < 256) {
            return BhsdCodec.BYTE1;
        }
        int h = 256 - L_TABLE[tDefL];
        for (int b = 2; b <= 5; b++) {
            BhsdCodec candidate = new BhsdCodec(b, h, 0, 0);
            if (candidate.largest() >= k) {
                return candidate;
            }
        }
        throw new IOException("No BHSD token codec accommodates favored table size: " + k);
    }
}
