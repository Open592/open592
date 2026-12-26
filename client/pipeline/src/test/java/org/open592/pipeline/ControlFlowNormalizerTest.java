package org.open592.pipeline;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.open592.pipeline.ast.AstPostProcessor;
import org.open592.pipeline.decompile.CompileResult;
import org.open592.pipeline.decompile.SourceCompiler;

/**
 * Unit tests for Stage 5 AST control-flow normalization covering ZKM-inverted {@code if (x != K)}
 * pyramids, redundant post-return {@code else} nesting, inverted early-return ladders, and
 * {@code switch} recovery.
 */
public final class ControlFlowNormalizerTest {

    /**
     * Flattens a ZKM-expanded {@code switch} pyramid with a synthetic local copy and trailing
     * ternary into a structured {@code switch} statement that compiles cleanly under JDK 27.
     *
     * @param tempDir temporary compilation directory
     * @throws Exception if file I/O or compilation fails
     */
    @Test
    public void recoversSwitchFromInvertedIfElsePyramid(@TempDir Path tempDir) throws Exception {
        String source = """
                final class SwitchPyramidSample {
                    static String lookup(int op) {
                        int copy = op;
                        if (copy != 0) {
                            if (copy != 1) {
                                if (copy != 2) {
                                    return copy == 3 ? "three" : null;
                                } else {
                                    return "two";
                                }
                            } else {
                                return "one";
                            }
                        } else {
                            return "zero";
                        }
                    }
                }
                """;

        AstPostProcessor processor = new AstPostProcessor();
        String output = processor.processSource(source, null);

        assertTrue(output.contains("switch(op)"), () -> "Expected switch(op) in:\n" + output);
        assertFalse(output.contains("int copy = op;"),
                () -> "Expected synthetic local copy inlined in:\n" + output);
        assertTrue(output.contains("case 0 ->"), () -> output);
        assertTrue(output.contains("case 3 ->"), () -> output);
        assertTrue(output.contains("default ->"), () -> output);
        assertFalse(output.contains("break;"), () -> output);
        assertCompiles(tempDir, "SwitchPyramidSample.java", output);
    }

    /**
     * Flattens an inverted early-return config decoder ladder (the {@code BasType.decodeOpcode}
     * pattern) into a single flat {@code switch} statement.
     *
     * @param tempDir temporary compilation directory
     * @throws Exception if file I/O or compilation fails
     */
    @Test
    public void flattensInvertedEarlyReturnLadderIntoSwitch(@TempDir Path tempDir)
            throws Exception {
        String source = """
                final class BasDecodeSample {
                    int a;
                    int b;
                    int c;
                    boolean d = true;

                    void decode(int opcode, int value) {
                        if (opcode == 1) {
                            this.a = value;
                            if (this.a == 65535) {
                                this.a = -1;
                                return;
                            }
                        } else {
                            if (opcode == 2) {
                                this.b = value;
                                return;
                            }
                            if (opcode != 4) {
                                if (opcode != 53) {
                                    if (opcode == 54) {
                                        this.c = value << 6;
                                        return;
                                    }
                                } else {
                                    this.d = false;
                                }
                                return;
                            }
                            this.c = value;
                        }
                    }
                }
                """;

        AstPostProcessor processor = new AstPostProcessor();
        String output = processor.processSource(source, null);

        assertTrue(output.contains("switch(opcode)"), () -> output);
        assertTrue(output.contains("case 1 ->"), () -> output);
        assertTrue(output.contains("case 2 ->"), () -> output);
        assertTrue(output.contains("case 4 ->"), () -> output);
        assertTrue(output.contains("case 53 ->"), () -> output);
        assertTrue(output.contains("case 54 ->"), () -> output);
        assertFalse(output.contains("break;"), () -> output);
        assertFalse(output.contains("opcode != 4"), () -> output);
        assertCompiles(tempDir, "BasDecodeSample.java", output);
    }

    /**
     * Unwraps deeply nested redundant {@code else} blocks following guaranteed-returning branches
     * without introducing duplicate local variable declarations.
     *
     * @param tempDir temporary compilation directory
     * @throws Exception if file I/O or compilation fails
     */
    @Test
    public void unwrapsRedundantElseChainAfterReturns(@TempDir Path tempDir) throws Exception {
        String source = """
                final class PacketDispatchSample {
                    static boolean handle(String op) {
                        if ("A".equals(op)) {
                            int v = 1;
                            return v == 1;
                        } else {
                            if ("B".equals(op)) {
                                int v = 2;
                                return v == 2;
                            } else {
                                if ("C".equals(op)) {
                                    return true;
                                }
                                return false;
                            }
                        }
                    }
                }
                """;

        AstPostProcessor processor = new AstPostProcessor();
        String output = processor.processSource(source, null);

        assertFalse(output.contains("} else {"),
                () -> "Expected redundant else removed:\n" + output);
        assertCompiles(tempDir, "PacketDispatchSample.java", output);
    }

    /**
     * Preserves loop-targeting unlabeled {@code break} statements by declining {@code switch}
     * synthesis while still flattening inverted {@code !=} branches into {@code if/else if}.
     *
     * @param tempDir temporary compilation directory
     * @throws Exception if file I/O or compilation fails
     */
    @Test
    public void declinesSwitchWhenCaseContainsUnlabeledLoopBreak(@TempDir Path tempDir)
            throws Exception {
        String source = """
                final class LoopBreakSample {
                    static int scan(int[] ops) {
                        int sum = 0;
                        for (int i = 0; i < ops.length; i++) {
                            int op = ops[i];
                            if (op != 1) {
                                if (op != 2) {
                                    if (op == 3) {
                                        break;
                                    }
                                } else {
                                    sum += 2;
                                }
                            } else {
                                sum += 1;
                            }
                        }
                        return sum;
                    }
                }
                """;

        AstPostProcessor processor = new AstPostProcessor();
        String output = processor.processSource(source, null);

        assertFalse(output.contains("switch("),
                () -> "Must not hijack loop break into switch:\n" + output);
        assertTrue(output.contains("if (op == 1)"), () -> output);
        assertTrue(output.contains("else if (op == 2)"), () -> output);
        assertTrue(output.contains("else if (op == 3)"), () -> output);
        assertCompiles(tempDir, "LoopBreakSample.java", output);
    }

    /**
     * Wraps conflicting case-scoped local declarations inside block statements and rejects
     * out-of-range {@code byte} switch labels so emitted {@code switch} statements always compile.
     *
     * @param tempDir temporary compilation directory
     * @throws Exception if file I/O or compilation fails
     */
    @Test
    public void isolatesCaseLocalVariableCollisionsAndRespectsNarrowRanges(@TempDir Path tempDir)
            throws Exception {
        String source = """
                final class SwitchSafetySample {
                    static int collide(int op) {
                        int out = 0;
                        if (op == 1) {
                            int tmp = 10;
                            out = tmp;
                        } else if (op == 2) {
                            int tmp = 20;
                            out = tmp;
                        } else if (op == 3) {
                            out = 30;
                        }
                        return out;
                    }

                    static int outOfByteRange(byte b) {
                        if (b == 1) {
                            return 1;
                        } else if (b == 2) {
                            return 2;
                        } else if (b == 200) {
                            return 3;
                        }
                        return 0;
                    }
                }
                """;

        AstPostProcessor processor = new AstPostProcessor();
        String output = processor.processSource(source, null);

        assertTrue(output.contains("switch(op)"), () -> output);
        assertFalse(output.contains("switch(b)"),
                () -> "Out-of-range byte label 200 must stay if/else if:\n" + output);
        assertCompiles(tempDir, "SwitchSafetySample.java", output);
    }

    /**
     * Preserves early {@code return} statements inside {@code switch} cases when code follows the
     * dispatch ladder in a {@code void} method.
     *
     * @param tempDir temporary compilation directory
     * @throws Exception if file I/O or compilation fails
     */
    @Test
    public void preservesEarlyReturnsWhenStatementsFollowSwitch(@TempDir Path tempDir)
            throws Exception {
        String source = """
                final class PostSwitchSample {
                    int value;

                    void run(int op) {
                        if (op == 1) {
                            this.value = 1;
                            return;
                        }
                        if (op == 2) {
                            this.value = 2;
                            return;
                        }
                        if (op == 3) {
                            this.value = 3;
                            return;
                        }
                        this.value = -1;
                    }
                }
                """;

        AstPostProcessor processor = new AstPostProcessor();
        String output = processor.processSource(source, null);

        assertTrue(output.contains("switch(op)"), () -> output);
        assertTrue(output.contains("return;"), () -> output);
        assertTrue(output.contains("this.value = -1;"), () -> output);
        assertCompiles(tempDir, "PostSwitchSample.java", output);
    }

    /**
     * Inverts De Morgan conjunctions of negated comparisons ({@code x != 1 && x != 5}) into
     * positive disjunctions ({@code x == 1 || x == 5}) when an {@code else} branch is present.
     *
     * @param tempDir temporary compilation directory
     * @throws Exception if file I/O or compilation fails
     */
    @Test
    public void invertsConjunctiveNegatedIfElseViaDeMorgan(@TempDir Path tempDir) throws Exception {
        String source = """
                final class DeMorganSample {
                    int x;

                    void decode(int op) {
                        if (op != 1 && op != 5) {
                            if (op == 2) {
                                this.x = 2;
                            } else if (op == 3) {
                                this.x = 3;
                            }
                        } else {
                            this.x = 15;
                        }
                    }
                }
                """;

        AstPostProcessor processor = new AstPostProcessor();
        String output = processor.processSource(source, null);

        assertTrue(output.contains("switch(op)"), () -> output);
        assertTrue(output.contains("case 1, 5 ->"), () -> output);
        assertFalse(output.contains("op != 1"), () -> output);
        assertCompiles(tempDir, "DeMorganSample.java", output);
    }

    /**
     * Normalizes inverted boolean ternaries (preserving NaN semantics for floating-point
     * comparisons), reversed {@code for}-loop bounds, dead pure boolean {@code if/else} branches,
     * and duplicated constant-boolean ternary returns.
     *
     * @param tempDir temporary compilation directory
     * @throws Exception if file I/O or compilation fails
     */
    @Test
    public void normalizesTernariesLoopBoundsDeadBoolBranchesAndConstantReturns(
            @TempDir Path tempDir) throws Exception {
        String source = """
                final class ReadabilityCleanupSample {
                    static float scale(float v, boolean fast) {
                        int limit = 4;
                        for (int i = 0; limit > i; i++) {
                            v += 1.0F;
                        }
                        if (v > 0.0F) {
                            boolean unusedA = true;
                        } else {
                            boolean unusedB = false;
                        }
                        float factor = !(v > 0.0F) ? 2.0F : 3.0F;
                        return !fast ? factor : factor * 2.0F;
                    }

                    static String checkOpaque(int[] pixels) {
                        boolean hasAlpha = false;
                        for (int i = 0; i < pixels.length; i++) {
                            int alpha = pixels[i] >>> 24;
                            if (alpha != 0 && alpha != 255) {
                                hasAlpha = true;
                                return hasAlpha ? "alpha" : "opaque";
                            }
                        }
                        return hasAlpha ? "alpha" : "opaque";
                    }
                }
                """;

        AstPostProcessor processor = new AstPostProcessor();
        String output = processor.processSource(source, null);

        assertTrue(output.contains("i < limit"), () -> output);
        assertFalse(output.contains("unusedA"), () -> output);
        assertFalse(output.contains("unusedB"), () -> output);
        assertTrue(output.contains("v > 0.0F ? 3.0F : 2.0F"), () -> output);
        assertTrue(output.contains("fast ? factor * 2.0F : factor"), () -> output);
        assertFalse(output.contains("hasAlpha"), () -> output);
        assertTrue(output.contains("return \"alpha\";"), () -> output);
        assertTrue(output.contains("return \"opaque\";"), () -> output);
        assertCompiles(tempDir, "ReadabilityCleanupSample.java", output);
    }

    private static void assertCompiles(Path tempDir, String fileName, String source)
            throws Exception {
        Path srcDir = Files.createDirectories(tempDir.resolve("src"));
        Path classesDir = tempDir.resolve("classes");
        Files.writeString(srcDir.resolve(fileName), source, StandardCharsets.UTF_8);
        CompileResult compile = new SourceCompiler(null).compileDirectory(srcDir, classesDir,
                List.of());
        assertTrue(compile.success(),
                () -> "Compile errors: " + compile.diagnostics() + "\n" + source);
    }
}
