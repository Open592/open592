package org.open592.runtime.pack200;

import java.io.EOFException;
import java.io.IOException;
import java.util.Arrays;

final class BandReader {

    private final byte[] data;
    private final int[] posRef;
    private byte[] bandHeaders = new byte[0];
    private int bhPos;
    private boolean haveSpecialFormats;

    BandReader(byte[] data, int[] posRef) {
        this.data = data;
        this.posRef = posRef;
    }

    int position() {
        return posRef[0];
    }

    void setPosition(int newPos) {
        posRef[0] = newPos;
    }

    void setSpecialFormats(boolean haveSpecialFormats, byte[] bandHeaders) {
        this.haveSpecialFormats = haveSpecialFormats;
        this.bandHeaders = bandHeaders;
        this.bhPos = 0;
    }

    void verifyBandHeadersConsumed() throws IOException {
        if (bhPos != bandHeaders.length) {
            throw new IOException("Unconsumed Pack200 band_headers bytes: "
                    + (bandHeaders.length - bhPos) + " remaining.");
        }
    }

    int readRawIntBigEndian() throws IOException {
        int pos = posRef[0];
        if (pos + 4 > data.length) {
            throw new EOFException("Unexpected end of stream reading 32-bit integer.");
        }
        posRef[0] = pos + 4;
        return ((data[pos] & 0xFF) << 24) | ((data[pos + 1] & 0xFF) << 16)
                | ((data[pos + 2] & 0xFF) << 8) | (data[pos + 3] & 0xFF);
    }

    int readUnsignedByte() throws IOException {
        int pos = posRef[0];
        if (pos >= data.length) {
            throw new EOFException("Unexpected end of stream reading byte.");
        }
        posRef[0] = pos + 1;
        return data[pos] & 0xFF;
    }

    byte[] readRawBytes(int count) throws IOException {
        if (count < 0) {
            throw new IOException("Negative raw byte length: " + count);
        }
        int pos = posRef[0];
        if (pos + count > data.length) {
            throw new EOFException("Unexpected end of stream reading " + count + " bytes.");
        }
        posRef[0] = pos + count;
        return Arrays.copyOfRange(data, pos, pos + count);
    }

    void skipRawBytes(long count) throws IOException {
        if (count < 0 || posRef[0] + count > data.length) {
            throw new EOFException("Cannot skip " + count + " bytes in Pack200 stream.");
        }
        posRef[0] = (int) (posRef[0] + count);
    }

    int readHeaderUnsigned5() throws IOException {
        return (int) BhsdCodec.UNSIGNED5.decodeOneLong(data, posRef, 0L);
    }

    long readHeaderUnsigned5Long() throws IOException {
        return BhsdCodec.UNSIGNED5.decodeOneLong(data, posRef, 0L);
    }

    int[] readBand(int count, BhsdCodec defaultCodec) throws IOException {
        return readBand(count, defaultCodec, true);
    }

    int[] readBand(int count, BhsdCodec defaultCodec, boolean allowSwitch) throws IOException {
        if (count < 0) {
            throw new IOException("Negative band element count: " + count);
        }
        if (count == 0) {
            return new int[0];
        }
        if (!allowSwitch || !haveSpecialFormats || defaultCodec == BhsdCodec.BYTE1) {
            return defaultCodec.decode(data, posRef, count);
        }
        long first = defaultCodec.decodeOneLong(data, posRef, 0L);
        int xb = -1;
        if (defaultCodec.s() > 0) {
            if (first >= -256L && first <= -1L) {
                xb = (int) (-1L - first);
            }
        } else if (first >= defaultCodec.l() && first <= defaultCodec.l() + 255L) {
            xb = (int) (first - defaultCodec.l());
        }
        if (xb < 0) {
            return defaultCodec.decodeWithFirst(data, posRef, count, first);
        }
        BandCodec switched = parseCodecSpecifier(xb, defaultCodec);
        return switched.decode(data, posRef, count);
    }

    BandCodec parseCodecSpecifier(int xb, BhsdCodec defaultCodec) throws IOException {
        if (xb == 0) {
            return defaultCodec;
        }
        if (xb >= 1 && xb <= 115) {
            return BhsdCodec.canonical(xb);
        }
        if (xb == 116) {
            int b1 = readBandHeaderByte();
            int b2 = readBandHeaderByte();
            int d = b1 & 1;
            int s = (b1 >>> 1) & 3;
            int b = (b1 >>> 3) + 1;
            int h = b2 + 1;
            try {
                return new BhsdCodec(b, h, s, d);
            } catch (IllegalArgumentException ex) {
                throw new IOException("Invalid arbitrary BHSD codec specifier.", ex);
            }
        }
        if (xb >= 117 && xb <= 140) {
            int spec = xb - 117;
            int kx = spec & 3;
            int kbFlag = (spec >>> 2) & 1;
            int abDef = spec >>> 3;
            int kb = kbFlag == 1 ? readBandHeaderByte() : 3;
            int k = (kb + 1) << (4 * kx);
            BandCodec aCodec = abDef == 1
                    ? defaultCodec
                    : parseCodecSpecifier(readBandHeaderByte(), defaultCodec);
            BandCodec bCodec = abDef == 2
                    ? defaultCodec
                    : parseCodecSpecifier(readBandHeaderByte(), defaultCodec);
            return new RunCodec(k, aCodec, bCodec);
        }
        if (xb >= 141 && xb <= 188) {
            int spec = xb - 141;
            boolean fDef = (spec & 1) != 0;
            boolean uDef = ((spec >>> 1) & 1) != 0;
            int tDefL = spec >>> 2;
            BandCodec fCodec = fDef
                    ? defaultCodec
                    : parseCodecSpecifier(readBandHeaderByte(), defaultCodec);
            BandCodec tCodec = tDefL > 0
                    ? null
                    : parseCodecSpecifier(readBandHeaderByte(), defaultCodec);
            BandCodec uCodec = uDef
                    ? defaultCodec
                    : parseCodecSpecifier(readBandHeaderByte(), defaultCodec);
            return new PopulationCodec(fCodec, tCodec, tDefL, uCodec);
        }
        throw new IOException("Unsupported Pack200 band coding specifier: " + xb);
    }

    private int readBandHeaderByte() throws IOException {
        if (bhPos >= bandHeaders.length) {
            throw new EOFException("Unexpected end of Pack200 band_headers.");
        }
        return bandHeaders[bhPos++] & 0xFF;
    }
}
