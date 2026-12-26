package org.open592.pipeline;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.open592.pipeline.ast.AstPostProcessor;
import org.open592.pipeline.decompile.CompileResult;
import org.open592.pipeline.decompile.SourceCompiler;
import org.open592.pipeline.mapping.MappingSet;
import org.open592.pipeline.model.BytecodeModel;

/**
 * Unit tests for Stage 5 {@link AstPostProcessor} verifying non-Javadoc comment stripping, Javadoc
 * injection with provenance, overload matching, and JDK 27 compile-readiness.
 */
public final class AstPostProcessorTest {

    /**
     * Strips inline and block comments from emitted Java source, injects mapped Javadoc comments,
     * and verifies the result compiles cleanly with {@code javac --release 27}.
     *
     * @param tempDir temporary test workspace
     * @throws Exception if file I/O or compilation fails
     */
    @Test
    public void stripsNonDocCommentsInjectsJavadocAndCompiles(@TempDir Path tempDir)
            throws Exception {
        Path srcDir = Files.createDirectories(tempDir.resolve("src"));
        Path classesDir = tempDir.resolve("classes");
        Files.writeString(srcDir.resolve("PacketSample.java"), """
                // Decompiler banner comment
                public final class PacketSample {
                    /* Synthetic field comment */
                    public int pos;

                    public int g1() {
                        // inline comment inside method
                        return this.pos++;
                    }
                }
                """, StandardCharsets.UTF_8);

        MappingSet mappings = MappingSet.builder(BytecodeModel.LIB_CLIENT)
                .putClass("iv", "PacketSample", "nxt:jagex3/Packet", "Byte buffer packet codec.")
                .putField(new MappingSet.FieldMapping("iv", "rb", "I", "pos", "nxt:jagex3/Packet",
                        "Current cursor position."))
                .putMethod(new MappingSet.MethodMapping("iv", "a", "()I", "g1", Map.of(),
                        "nxt:jagex3/Packet", "Reads an unsigned byte."))
                .build();

        AstPostProcessor processor = new AstPostProcessor();
        AstPostProcessor.ProcessReport report = processor.processDirectory(srcDir, mappings);
        assertEquals(1, report.filesProcessed());
        assertEquals(1, report.filesModified());
        assertEquals(3, report.commentsStripped());
        assertEquals(3, report.javadocsInjected());
        assertTrue(report.parseFailures().isEmpty());

        String output = Files.readString(srcDir.resolve("PacketSample.java"),
                StandardCharsets.UTF_8);
        assertFalse(output.contains("// Decompiler banner comment"));
        assertFalse(output.contains("/* Synthetic field comment */"));
        assertFalse(output.contains("// inline comment inside method"));
        assertTrue(output.contains("Byte buffer packet codec."));
        assertTrue(output.contains("Current cursor position."));
        assertTrue(output.contains("Reads an unsigned byte."));
        assertTrue(output.contains("nxt:jagex3/Packet"));

        CompileResult compile = new SourceCompiler(null).compileDirectory(srcDir, classesDir,
                List.of());
        assertTrue(compile.success(), () -> "Compile errors: " + compile.diagnostics());
    }

    /**
     * Widens narrow {@code byte}/{@code short} local variables mutated by compound assignments or
     * increment operators back to {@code int} so JLS implicit narrowing cannot corrupt 32-bit
     * bytecode loops.
     */
    @Test
    public void widensCompoundMutatedByteAndShortLocalsToInt() {
        AstPostProcessor processor = new AstPostProcessor();
        String output = processor.processSource("""
                final class HashCapacitySample {
                    static int capacity(int target) {
                        byte cap = 1;
                        while (target >= cap) {
                            cap <<= 1;
                        }
                        byte unchanged = 5;
                        return cap + unchanged;
                    }
                }
                """, null);

        assertTrue(output.contains("int cap = 1;"), () -> "Expected int cap in:\n" + output);
        assertTrue(output.contains("byte unchanged = 5;"),
                () -> "Expected unmutated byte unchanged in:\n" + output);
    }

    /**
     * Unwraps fabricated narrow casts on literal-initialized {@code byte}/{@code short} local
     * variables that are not stored into narrow sinks (such as Huffman/Vorbis tree indices).
     */
    @Test
    public void unwrapsFabricatedNarrowCastLocalsToInt() {
        AstPostProcessor processor = new AstPostProcessor();
        String output = processor.processSource("""
                final class TreeWalkSample {
                    int[] tree = new int[2048];
                    int walk(boolean bit) {
                        byte index = 0;
                        while (this.tree[index] >= 0) {
                            index = (byte) (bit ? this.tree[index] : index + 1);
                        }
                        return ~this.tree[index];
                    }
                }
                """, null);

        assertTrue(output.contains("int index = 0;"), () -> "Expected int index in:\n" + output);
        assertFalse(output.contains("(byte)"),
                () -> "Expected fabricated (byte) cast removed in:\n" + output);
    }

    /**
     * Unwraps fabricated narrow casts stored into {@code int[]} arrays while preserving genuine
     * narrow locals stored into {@code byte[]} arrays.
     */
    @Test
    public void distinguishesWideIntArrayTargetsFromNarrowByteArraySinks() {
        AstPostProcessor processor = new AstPostProcessor();
        String output = processor.processSource("""
                final class GroundTextureSample {
                    void populate(boolean flag, int texA, int texB) {
                        int[] textures = new int[4];
                        byte texId = -1;
                        if (flag) {
                            texId = (byte) (texA > 0 ? texA : texB);
                        }
                        textures[0] = texId;
                        byte[] raw = new byte[4];
                        byte delta = 0;
                        for (int i = 0; i < 4; i++) {
                            delta += 1;
                            raw[i] = delta;
                        }
                    }
                }
                """, null);

        assertTrue(output.contains("int texId = -1;"), () -> "Expected int texId in:\n" + output);
        assertFalse(output.contains("(byte)"),
                () -> "Expected fabricated (byte) cast removed in:\n" + output);
        assertTrue(output.contains("byte delta = 0;"),
                () -> "Expected byte delta preserved for byte[] sink in:\n" + output);
    }

    /**
     * Injects Javadocs onto overloaded constructors ({@code <init>}) by exact parameter type and
     * onto methods whose dummy parameters were removed or reordered in Stage 3.
     */
    @Test
    public void injectsJavadocsOnOverloadedConstructorsAndDummyStrippedMethods() {
        MappingSet mappings = MappingSet.builder(BytecodeModel.LIB_CLIENT)
                .putClass("ni", "Packet", "nxt:jagex3/Packet", "Byte packet buffer.")
                .putMethod(new MappingSet.MethodMapping("ni", "<init>", "(I)V", "<init>", "",
                        Map.of(0, "capacity"), List.of(), "nxt:jagex3/Packet",
                        "Allocates a Packet with the requested capacity."))
                .putMethod(new MappingSet.MethodMapping("ni", "<init>", "([B)V", "<init>", "",
                        Map.of(0, "data"), List.of(), "nxt:jagex3/Packet",
                        "Wraps an existing backing byte array."))
                .putMethod(new MappingSet.MethodMapping("ni", "g", "(B)I", "g2", "", Map.of(),
                        List.of(), "nxt:jagex3/Packet", "Reads an unsigned big-endian 16-bit int."))
                .putMethod(new MappingSet.MethodMapping("ni", "a", "(IZ[BI)V", "pArrayBuffer", "",
                        Map.of(2, "src", 0, "offset", 3, "length"), List.of(2, 0, 3, 1),
                        "nxt:jagex3/Packet", "Copies a byte slice into the packet buffer."))
                .build();

        AstPostProcessor processor = new AstPostProcessor();
        String output = processor.processSource("""
                final class Packet {
                    Packet(int capacity) {
                    }

                    Packet(byte[] data) {
                    }

                    final int g2() {
                        return 0;
                    }

                    final void pArrayBuffer(byte[] src, int offset, int length) {
                    }
                }
                """, mappings);

        assertTrue(output.contains("Allocates a Packet with the requested capacity."),
                () -> "Missing int ctor Javadoc in:\n" + output);
        assertTrue(output.contains("Wraps an existing backing byte array."),
                () -> "Missing byte[] ctor Javadoc in:\n" + output);
        assertTrue(output.contains("Reads an unsigned big-endian 16-bit int."),
                () -> "Missing dummy-stripped g2 Javadoc in:\n" + output);
        assertTrue(output.contains("Copies a byte slice into the packet buffer."),
                () -> "Missing reordered+stripped pArrayBuffer Javadoc in:\n" + output);
    }

    /**
     * Formats bitwise mask literals and 32-bit ARGB color constants in uppercase hexadecimal while
     * leaving decimal sentinels such as {@code -1000000}, {@code -999999}, and {@code -2147483647}
     * untouched.
     *
     * @param tempDir temporary compilation directory
     * @throws Exception if file I/O or compilation fails
     */
    @Test
    public void formatsHexBitmasksAndArgbColorLiteralsWithoutTouchingSentinels(
            @TempDir Path tempDir) throws Exception {
        AstPostProcessor processor = new AstPostProcessor();
        String output = processor.processSource("""
                final class HexLiteralSample {
                    static int blend(int a, int b) {
                        int black = -16777216;
                        int overlay = -1713569622;
                        int sentinel = -999999;
                        int minSentinel = -2147483647;
                        int masked = (a & 255) | (b & 16777215);
                        int rb = (a & 16711935) + (b & -16711936);
                        return black ^ overlay ^ sentinel ^ minSentinel ^ masked ^ rb;
                    }
                }
                """, null);

        assertTrue(output.contains("int black = 0xFF000000;"), () -> output);
        assertTrue(output.contains("int overlay = 0x99DD00AA;"), () -> output);
        assertTrue(output.contains("int sentinel = -999999;"), () -> output);
        assertTrue(output.contains("int minSentinel = -2147483647;"), () -> output);
        assertTrue(output.contains("a & 0xFF"), () -> output);
        assertTrue(output.contains("b & 0xFFFFFF"), () -> output);
        assertTrue(output.contains("a & 0xFF00FF"), () -> output);
        assertTrue(output.contains("b & 0xFF00FF00"), () -> output);

        Path srcDir = Files.createDirectories(tempDir.resolve("src"));
        Path classesDir = tempDir.resolve("classes");
        Files.writeString(srcDir.resolve("HexLiteralSample.java"), output, StandardCharsets.UTF_8);
        CompileResult compile = new SourceCompiler(null).compileDirectory(srcDir, classesDir,
                List.of());
        assertTrue(compile.success(), () -> "Compile errors: " + compile.diagnostics());
    }
}
