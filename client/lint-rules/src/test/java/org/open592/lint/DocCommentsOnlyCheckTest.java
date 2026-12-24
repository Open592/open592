package org.open592.lint;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

import com.puppycrawl.tools.checkstyle.Checker;
import com.puppycrawl.tools.checkstyle.DefaultConfiguration;
import com.puppycrawl.tools.checkstyle.api.AuditEvent;
import com.puppycrawl.tools.checkstyle.api.AuditListener;
import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Unit tests verifying {@link DocCommentsOnlyCheck} enforces the doc-comments-only policy. */
public final class DocCommentsOnlyCheckTest {

    /** Verifies Javadoc on public API declarations produces zero violations. */
    @Test
    public void allowsPublicJavadoc(@TempDir Path tempDir) throws Exception {
        String source = """
                package sample;

                /** Public API type. */
                public final class Sample {

                    /** Public constant. */
                    public static final int VALUE = 1;

                    /** Public constructor. */
                    public Sample() {}

                    /** Public method. */
                    @Deprecated
                    public int compute() {
                        return helper();
                    }

                    private int helper() {
                        return VALUE;
                    }
                }
                """;
        List<String> violations = runCheck(tempDir, "Sample.java", source);
        assertEquals(List.of(), violations);
    }

    /** Verifies Javadoc on implicit-public interface methods produces zero violations. */
    @Test
    public void allowsInterfaceMethodJavadoc(@TempDir Path tempDir) throws Exception {
        String source = """
                package sample;

                /** Public API interface. */
                public interface Api {
                    /** Computes a value. */
                    int compute();
                }
                """;
        List<String> violations = runCheck(tempDir, "Api.java", source);
        assertEquals(List.of(), violations);
    }

    /** Verifies inline double-slash comments are rejected. */
    @Test
    public void rejectsInlineComment(@TempDir Path tempDir) throws Exception {
        String source = """
                package sample;

                /** Public API type. */
                public final class Sample {
                    /** Public method. */
                    public int compute() {
                        // forbidden inline comment
                        return 1;
                    }
                }
                """;
        List<String> violations = runCheck(tempDir, "Sample.java", source);
        assertFalse(violations.isEmpty());
    }

    /** Verifies non-Javadoc block comments are rejected. */
    @Test
    public void rejectsBlockComment(@TempDir Path tempDir) throws Exception {
        String source = """
                package sample;

                /* forbidden block comment */
                public final class Sample {}
                """;
        List<String> violations = runCheck(tempDir, "Sample.java", source);
        assertFalse(violations.isEmpty());
    }

    /** Verifies Javadoc comments on private members are rejected. */
    @Test
    public void rejectsPrivateJavadoc(@TempDir Path tempDir) throws Exception {
        String source = """
                package sample;

                /** Public API type. */
                public final class Sample {
                    /** Forbidden private Javadoc. */
                    private int value() {
                        return 1;
                    }
                }
                """;
        List<String> violations = runCheck(tempDir, "Sample.java", source);
        assertFalse(violations.isEmpty());
    }

    /**
     * Verifies reasoned open592-lint-ignore bypasses are accepted for inline, block, and private
     * Javadoc.
     */
    @Test
    public void allowsReasonedLintBypassComments(@TempDir Path tempDir) throws Exception {
        String source = """
                package sample;

                /** Public API type. */
                public final class Sample {
                    // open592-lint-ignore(doc-comments-only): Private helper documents byte-packing ABI invariants.
                    /** Explicitly bypassed private Javadoc comment. */
                    private int value() {
                        /* open592-lint-ignore(doc-comments-only): Client revision 592 expects signed byte overflow here. */
                        return 1;
                    }
                }
                """;
        List<String> violations = runCheck(tempDir, "Sample.java", source);
        assertEquals(List.of(), violations);
    }

    /** Verifies unreasoned, unknown-rule, and Checkstyle-off bypasses are rejected. */
    @Test
    public void rejectsInvalidLintBypassComments(@TempDir Path tempDir) throws Exception {
        String source = """
                package sample;

                /** Public API type. */
                public final class Sample {
                    /** Public method. */
                    public int compute() {
                        // open592-lint-ignore(doc-comments-only): too short
                        // open592-lint-ignore(unknown-rule): Unknown rule should always fail validation.
                        // CHECKSTYLE:OFF
                        return 1;
                    }
                }
                """;
        List<String> violations = runCheck(tempDir, "Sample.java", source);
        assertEquals(3, violations.size());
    }

    private static List<String> runCheck(Path tempDir, String fileName, String source)
            throws Exception {
        Path file = tempDir.resolve(fileName);
        Files.writeString(file, source, StandardCharsets.UTF_8);

        DefaultConfiguration checkConfig = new DefaultConfiguration(
                DocCommentsOnlyCheck.class.getName());
        DefaultConfiguration treeWalker = new DefaultConfiguration("TreeWalker");
        treeWalker.addChild(checkConfig);
        DefaultConfiguration rootConfig = new DefaultConfiguration("Checker");
        rootConfig.addChild(treeWalker);

        List<String> messages = new ArrayList<>();
        Checker checker = new Checker();
        try {
            checker.setModuleClassLoader(DocCommentsOnlyCheck.class.getClassLoader());
            checker.configure(rootConfig);
            checker.addListener(new AuditListener() {
                @Override
                public void auditStarted(AuditEvent event) {
                }

                @Override
                public void auditFinished(AuditEvent event) {
                }

                @Override
                public void fileStarted(AuditEvent event) {
                }

                @Override
                public void fileFinished(AuditEvent event) {
                }

                @Override
                public void addError(AuditEvent event) {
                    messages.add(event.getLine() + ": " + event.getMessage());
                }

                @Override
                public void addException(AuditEvent event, Throwable throwable) {
                    messages.add("EXCEPTION: " + throwable.getMessage());
                }
            });
            checker.process(List.of(new File(file.toUri())));
        } finally {
            checker.destroy();
        }
        return messages;
    }
}
