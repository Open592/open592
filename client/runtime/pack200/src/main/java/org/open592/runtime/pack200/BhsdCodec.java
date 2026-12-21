package org.open592.runtime.pack200;

import java.io.EOFException;
import java.io.IOException;

final class BhsdCodec implements BandCodec {

    private static final long MAX_CARDINALITY = 1L << 32;
    private static final int[] CANONICAL_B5_H = {4, 16, 32, 64, 128};
    private static final int[] CANONICAL_UNSIGNED_H = {192, 224, 240, 248, 252};
    private static final int[] CANONICAL_DELTA_H = {8, 16, 32, 64, 128, 192, 224, 240, 248};

    static final BhsdCodec BYTE1 = new BhsdCodec(1, 256, 0, 0);
    static final BhsdCodec CHAR3 = new BhsdCodec(3, 128, 0, 0);
    static final BhsdCodec UNSIGNED5 = new BhsdCodec(5, 64, 0, 0);
    static final BhsdCodec SIGNED5 = new BhsdCodec(5, 64, 1, 0);
    static final BhsdCodec UDELTA5 = new BhsdCodec(5, 64, 0, 1);
    static final BhsdCodec DELTA5 = new BhsdCodec(5, 64, 1, 1);
    static final BhsdCodec MDELTA5 = new BhsdCodec(5, 64, 2, 1);
    static final BhsdCodec BCI5 = new BhsdCodec(5, 4, 0, 0);
    static final BhsdCodec BRANCH5 = new BhsdCodec(5, 4, 2, 0);

    private static final BhsdCodec[] CANONICAL = buildCanonicalTable();

    private final int b;
    private final int h;
    private final int s;
    private final int d;
    private final int l;
    private final long rawCardinality;
    private final long cardinality;
    private final long smallest;
    private final long largest;

    BhsdCodec(int b, int h, int s, int d) {
        if (b < 1 || b > 5) {
            throw new IllegalArgumentException("BHSD parameter B out of range [1..5]: " + b);
        }
        if (h < 1 || h > 256) {
            throw new IllegalArgumentException("BHSD parameter H out of range [1..256]: " + h);
        }
        if (b == 1 && h != 256) {
            throw new IllegalArgumentException("BHSD with B=1 requires H=256, got: " + h);
        }
        if (s < 0 || s > 2) {
            throw new IllegalArgumentException("BHSD parameter S out of range [0..2]: " + s);
        }
        if (d < 0 || d > 1) {
            throw new IllegalArgumentException("BHSD parameter D out of range [0..1]: " + d);
        }
        this.b = b;
        this.h = h;
        this.s = s;
        this.d = d;
        this.l = 256 - h;

        long card = 0L;
        long mult = 1L;
        for (int i = 0; i < b - 1; i++) {
            card += this.l * mult;
            mult *= h;
        }
        card += 256L * mult;
        this.rawCardinality = card;
        this.cardinality = Math.min(card, MAX_CARDINALITY);

        if (s == 0) {
            this.smallest = 0L;
            this.largest = Math.min(card - 1L, MAX_CARDINALITY - 1L);
        } else if (card >= MAX_CARDINALITY) {
            this.smallest = Integer.MIN_VALUE;
            this.largest = Integer.MAX_VALUE;
        } else {
            this.smallest = -(card >> s);
            this.largest = card - 1L - (card >> s);
        }
    }

    static BhsdCodec canonical(int encoding) throws IOException {
        if (encoding < 1 || encoding >= CANONICAL.length) {
            throw new IOException("Invalid canonical BHSD encoding index: " + encoding);
        }
        return CANONICAL[encoding];
    }

    int b() {
        return b;
    }

    int h() {
        return h;
    }

    int s() {
        return s;
    }

    int d() {
        return d;
    }

    int l() {
        return l;
    }

    long cardinality() {
        return cardinality;
    }

    long smallest() {
        return smallest;
    }

    long largest() {
        return largest;
    }

    long decodeOneLong(byte[] data, int[] posRef, long last) throws IOException {
        int pos = posRef[0];
        if (pos >= data.length) {
            throw new EOFException("Unexpected end of Pack200 stream while decoding BHSD value.");
        }
        int b0 = data[pos++] & 0xFF;
        long u = b0;
        if (b > 1 && b0 >= l) {
            long mult = h;
            for (int i = 1; i < b; i++) {
                if (pos >= data.length) {
                    throw new EOFException("Truncated multi-byte BHSD value in Pack200 stream.");
                }
                int bi = data[pos++] & 0xFF;
                u += bi * mult;
                if (bi < l || i == b - 1) {
                    break;
                }
                mult *= h;
            }
        }
        posRef[0] = pos;

        long x;
        if (s == 0) {
            x = u;
        } else {
            long mask = (1L << s) - 1L;
            if ((u & mask) == mask) {
                x = -(u >>> s) - 1L;
            } else {
                x = u - (u >>> s);
                if (rawCardinality >= MAX_CARDINALITY) {
                    x = signExtend32(x);
                }
            }
        }

        if (d == 1) {
            x = last + x;
            if (s == 0) {
                if (rawCardinality >= MAX_CARDINALITY) {
                    x = x & 0xFFFFFFFFL;
                } else {
                    x = Math.floorMod(x, cardinality);
                }
            } else if (rawCardinality >= MAX_CARDINALITY) {
                x = signExtend32(x);
            } else {
                while (x < smallest) {
                    x += cardinality;
                }
                while (x > largest) {
                    x -= cardinality;
                }
            }
        }
        return x;
    }

    int[] decodeWithFirst(byte[] data, int[] posRef, int count, long firstValue)
            throws IOException {
        int[] values = new int[count];
        if (count == 0) {
            return values;
        }
        values[0] = (int) firstValue;
        long last = firstValue;
        for (int i = 1; i < count; i++) {
            long decoded = decodeOneLong(data, posRef, last);
            values[i] = (int) decoded;
            last = decoded;
        }
        return values;
    }

    @Override
    public int[] decode(byte[] data, int[] posRef, int count) throws IOException {
        int[] values = new int[count];
        long last = 0L;
        for (int i = 0; i < count; i++) {
            long decoded = decodeOneLong(data, posRef, last);
            values[i] = (int) decoded;
            last = decoded;
        }
        return values;
    }

    private static long signExtend32(long value) {
        return (int) value;
    }

    private static BhsdCodec[] buildCanonicalTable() {
        BhsdCodec[] table = new BhsdCodec[116];
        int idx = 1;
        for (int bVal = 1; bVal <= 4; bVal++) {
            for (int dVal = 0; dVal <= 1; dVal++) {
                for (int sVal = 0; sVal <= 1; sVal++) {
                    table[idx++] = new BhsdCodec(bVal, 256, sVal, dVal);
                }
            }
        }
        for (int dVal = 0; dVal <= 1; dVal++) {
            for (int hVal : CANONICAL_B5_H) {
                for (int sVal = 0; sVal <= 2; sVal++) {
                    table[idx++] = new BhsdCodec(5, hVal, sVal, dVal);
                }
            }
        }
        for (int bVal = 2; bVal <= 4; bVal++) {
            for (int hVal : CANONICAL_UNSIGNED_H) {
                table[idx++] = new BhsdCodec(bVal, hVal, 0, 0);
            }
            for (int hVal : CANONICAL_DELTA_H) {
                for (int sVal = 0; sVal <= 1; sVal++) {
                    table[idx++] = new BhsdCodec(bVal, hVal, sVal, 1);
                }
            }
        }
        return table;
    }
}
