package org.open592.runtime.pack200;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.util.TraceClassVisitor;

/** Unit tests for Pack200 codecs, band switching, and classfile emission. */
public final class Pack200CodecTest {

    /**
     * Verifies BHSD decoding across unsigned, signed, doubly-signed, and delta codec
     * configurations.
     *
     * @throws IOException if decoding fails unexpectedly
     */
    @Test
    public void bhsdDecodesUnsignedSignedAndDeltaVariants() throws IOException {
        byte[] unsignedBytes = new byte[]{0, (byte) 191, (byte) 192, 0, (byte) 193, 1};
        int[] uPos = new int[]{0};
        assertArrayEquals(new int[]{0, 191, 192, 257},
                BhsdCodec.UNSIGNED5.decode(unsignedBytes, uPos, 4));
        assertEquals(unsignedBytes.length, uPos[0]);

        byte[] signedBytes = new byte[]{0, 1, 2, 3, 4, 5};
        int[] sPos = new int[]{0};
        assertArrayEquals(new int[]{0, -1, 1, -2, 2, -3},
                BhsdCodec.SIGNED5.decode(signedBytes, sPos, 6));

        byte[] branchBytes = new byte[]{0, 1, 2, 3, 4, 5, 6, 7};
        int[] bPos = new int[]{0};
        assertArrayEquals(new int[]{0, 1, 2, -1, 3, 4, 5, -2},
                BhsdCodec.BRANCH5.decode(branchBytes, bPos, 8));

        byte[] deltaBytes = new byte[]{10, 4, 1, 6};
        int[] dPos = new int[]{0};
        assertArrayEquals(new int[]{5, 7, 6, 9}, BhsdCodec.DELTA5.decode(deltaBytes, dPos, 4));

        BhsdCodec byteDeltaUnsigned = new BhsdCodec(1, 256, 0, 1);
        int[] wrapPos = new int[]{0};
        assertArrayEquals(new int[]{250, 4, 3},
                byteDeltaUnsigned.decode(new byte[]{(byte) 250, 10, (byte) 255}, wrapPos, 3));

        BhsdCodec byteDeltaSigned = new BhsdCodec(1, 256, 1, 1);
        int[] sWrapPos = new int[]{0};
        assertArrayEquals(new int[]{100, -106},
                byteDeltaSigned.decode(new byte[]{(byte) 200, 100}, sWrapPos, 2));
    }

    /**
     * Verifies 32-bit sign conversion wraparound for full-range {@code S=2} codecs.
     *
     * @throws IOException if decoding fails unexpectedly
     */
    @Test
    public void bhsdHandlesFullRangeS2SignWraparound() throws IOException {
        BhsdCodec s2Unsigned5 = new BhsdCodec(5, 64, 2, 0);
        byte[] minNegBytes = encodeUnsigned5(0xFFFFFFFFL);
        int[] pos1 = new int[]{0};
        assertEquals(-1073741824, (int) s2Unsigned5.decodeOneLong(minNegBytes, pos1, 0L));

        byte[] wrapNegBytes = encodeUnsigned5(0xFFFFFFFEL);
        int[] pos2 = new int[]{0};
        assertEquals(-1073741825, (int) s2Unsigned5.decodeOneLong(wrapNegBytes, pos2, 0L));
    }

    /**
     * Verifies canonical BHSD table lookups and rejection of out-of-range indices.
     *
     * @throws IOException if a valid lookup fails unexpectedly
     */
    @Test
    public void canonicalCodecTableMatchesSpecification() throws IOException {
        BhsdCodec c1 = BhsdCodec.canonical(1);
        assertEquals(1, c1.b());
        assertEquals(256, c1.h());
        assertEquals(0, c1.s());
        assertEquals(0, c1.d());

        BhsdCodec c20 = BhsdCodec.canonical(20);
        assertEquals(5, c20.b());
        assertEquals(16, c20.h());
        assertEquals(0, c20.s());
        assertEquals(0, c20.d());

        BhsdCodec c42 = BhsdCodec.canonical(42);
        assertEquals(5, c42.b());
        assertEquals(64, c42.h());
        assertEquals(1, c42.s());
        assertEquals(1, c42.d());

        BhsdCodec c47 = BhsdCodec.canonical(47);
        assertEquals(2, c47.b());
        assertEquals(192, c47.h());

        BhsdCodec c52 = BhsdCodec.canonical(52);
        assertEquals(2, c52.b());
        assertEquals(8, c52.h());
        assertEquals(0, c52.s());
        assertEquals(1, c52.d());

        BhsdCodec c70 = BhsdCodec.canonical(70);
        assertEquals(3, c70.b());
        assertEquals(192, c70.h());

        BhsdCodec c115 = BhsdCodec.canonical(115);
        assertEquals(4, c115.b());
        assertEquals(248, c115.h());
        assertEquals(1, c115.s());
        assertEquals(1, c115.d());

        assertThrows(IOException.class, () -> BhsdCodec.canonical(0));
        assertThrows(IOException.class, () -> BhsdCodec.canonical(116));
    }

    /**
     * Verifies band coding switches for explicit default escape, arbitrary BHSD, run-length, and
     * population codecs.
     *
     * @throws IOException if decoding fails unexpectedly
     */
    @Test
    public void bandReaderDecodesDefaultEscapeArbitraryRunAndPopulation() throws IOException {
        byte[] escapedDefault = new byte[]{1, 1, 2};
        BandReader reader1 = new BandReader(escapedDefault, new int[]{0});
        reader1.setSpecialFormats(true, new byte[0]);
        assertArrayEquals(new int[]{-1, 0}, reader1.readBand(2, BhsdCodec.DELTA5));

        byte[] arbBand = concat(encodeUnsigned5(192L + 116L), new byte[]{5, 10, 20});
        BandReader reader2 = new BandReader(arbBand, new int[]{0});
        reader2.setSpecialFormats(true, new byte[]{(byte) (1 + (0 << 1) + (0 << 3)), (byte) 255});
        assertArrayEquals(new int[]{5, 15, 35}, reader2.readBand(3, BhsdCodec.UNSIGNED5));
        reader2.verifyBandHeadersConsumed();

        byte[] runBand = concat(encodeUnsigned5(192L + (117 + 0 + 4 + 8 * 2)),
                new byte[]{7, 8, 10, 20});
        BandReader reader3 = new BandReader(runBand, new int[]{0});
        reader3.setSpecialFormats(true, new byte[]{1, 1});
        assertArrayEquals(new int[]{7, 8, 10, 20}, reader3.readBand(4, BhsdCodec.UNSIGNED5));
        reader3.verifyBandHeadersConsumed();

        byte[] popBand = concat(encodeUnsigned5(192L + (141 + 0 + 2 + 4)),
                new byte[]{10, 20, 10, 1, 0, 2, 0, 1, 99, 77});
        BandReader reader4 = new BandReader(popBand, new int[]{0});
        reader4.setSpecialFormats(true, new byte[]{1});
        assertArrayEquals(new int[]{10, 99, 20, 77, 10}, reader4.readBand(5, BhsdCodec.UNSIGNED5));
        reader4.verifyBandHeadersConsumed();
    }

    /**
     * Verifies population coding with more than 255 favored entries derives a multi-byte token
     * codec from {@code L}.
     *
     * @throws IOException if decoding fails unexpectedly
     */
    @Test
    public void populationCodecDerivesMultiByteTokenCodecAbove255Favorites() throws IOException {
        ByteArrayOutputStream stream = new ByteArrayOutputStream();
        for (int i = 1; i <= 260; i++) {
            stream.write(encodeUnsigned5(i));
        }
        stream.write(encodeUnsigned5(1));
        stream.write(0);
        stream.write(1);
        stream.write(255);
        stream.write(0);
        stream.write(8);
        stream.write(1);
        stream.write(encodeUnsigned5(9999));

        PopulationCodec pop = new PopulationCodec(BhsdCodec.UNSIGNED5, null, 1,
                BhsdCodec.UNSIGNED5);
        int[] pos = new int[]{0};
        int[] decoded = pop.decode(stream.toByteArray(), pos, 4);
        assertArrayEquals(new int[]{9999, 1, 255, 260}, decoded);
        assertEquals(stream.size(), pos[0]);
    }

    /**
     * Verifies {@link ClassFileWriter} emits valid classfiles parseable by ASM including narrow
     * {@code ldc} pre-allocation and modified UTF-8 encoding.
     *
     * @throws IOException if classfile emission fails unexpectedly
     */
    @Test
    public void classFileWriterEmitsValidJvmClassfile() throws IOException {
        ClassFileWriter.ConstantPoolBuilder cp = new ClassFileWriter.ConstantPoolBuilder();
        int narrowStrIdx = cp.preAllocateString("hello\u0000\u00E9\u2603");
        int narrowIntIdx = cp.preAllocateInt(424242);
        cp.finishPreAllocations();
        assertTrue(narrowStrIdx >= 1 && narrowStrIdx <= 255);
        assertTrue(narrowIntIdx >= 1 && narrowIntIdx <= 255);

        byte[] codeBytes = new byte[]{18, (byte) narrowStrIdx, 87, 18, (byte) narrowIntIdx,
                (byte) 172};
        byte[] codeAttr = ClassFileWriter.buildCodeAttribute(cp, 2, 1, codeBytes, List.of(),
                List.of(new ClassFileWriter.AttributeData("LineNumberTable",
                        ClassFileWriter.buildLineNumberTableAttribute(
                                List.of(new ClassFileWriter.LineNumberEntry(0, 12))))));

        ClassFileWriter.FieldData field = new ClassFileWriter.FieldData(
                Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC | Opcodes.ACC_FINAL, "VALUE", "J",
                List.of(new ClassFileWriter.AttributeData("ConstantValue",
                        ClassFileWriter.buildU2Attribute(cp.addLong(1234567890123L)))));
        ClassFileWriter.MethodData method = new ClassFileWriter.MethodData(
                Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, "answer", "()I",
                List.of(new ClassFileWriter.AttributeData("Code", codeAttr),
                        new ClassFileWriter.AttributeData("Synthetic", new byte[0])));

        byte[] bytes = ClassFileWriter.writeClass(cp, 3, 45, Opcodes.ACC_PUBLIC | Opcodes.ACC_SUPER,
                "sample/Demo", "java/lang/Object", List.of(), List.of(field), List.of(method),
                List.of(new ClassFileWriter.AttributeData("SourceFile",
                        ClassFileWriter.buildU2Attribute(cp.addUtf8("Demo.java")))));

        ClassNode node = new ClassNode();
        new ClassReader(bytes).accept(node, 0);
        assertEquals("sample/Demo", node.name);
        assertEquals("java/lang/Object", node.superName);
        assertEquals(1, node.fields.size());
        assertEquals(1234567890123L, node.fields.get(0).value);
        assertEquals(1, node.methods.size());
        assertEquals("answer", node.methods.get(0).name);
        assertEquals("Demo.java", node.sourceFile);

        StringWriter trace = new StringWriter();
        node.accept(new TraceClassVisitor(new PrintWriter(trace)));
        assertNotNull(trace.toString());
        assertTrue(trace.toString().contains("LDC 424242"));
    }

    private static byte[] concat(byte[] first, byte[] second) {
        byte[] merged = new byte[first.length + second.length];
        System.arraycopy(first, 0, merged, 0, first.length);
        System.arraycopy(second, 0, merged, first.length, second.length);
        return merged;
    }

    private static byte[] encodeUnsigned5(long value) {
        if (value < 192L) {
            return new byte[]{(byte) value};
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream(5);
        long rem = value;
        for (int i = 0; i < 4; i++) {
            long low = 192L + ((rem - 192L) & 63L);
            out.write((int) low);
            rem = (rem - low) >>> 6;
            if (rem < 192L) {
                out.write((int) rem);
                return out.toByteArray();
            }
        }
        out.write((int) rem);
        return out.toByteArray();
    }
}
