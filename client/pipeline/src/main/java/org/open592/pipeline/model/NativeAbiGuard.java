package org.open592.pipeline.model;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.FieldNode;
import org.objectweb.asm.tree.MethodNode;

/**
 * JNI ABI protection guard enforcing the revision 592 native contract across all 18 native-bearing
 * client classes (363 native methods), {@code jaggl/memory/NativeBuffer}, the 4 {@code qa} JNI
 * callback methods, {@code nativeid:J}/{@code peer:J} handle fields, and the 4
 * {@code nativeadvert/browsercontrol} viewer methods.
 */
public final class NativeAbiGuard {

    /** Expected total number of native-bearing client classes in the full revision 592 corpus. */
    public static final int EXPECTED_CLIENT_NATIVE_CLASS_COUNT = 18;

    /** Expected total number of declared native methods across the 18 client classes. */
    public static final int EXPECTED_CLIENT_NATIVE_METHOD_COUNT = 363;

    /** Expected total number of native methods in {@code nativeadvert/browsercontrol}. */
    public static final int EXPECTED_VIEWER_NATIVE_METHOD_COUNT = 4;

    /** The 14 default-package {@code sw3d} native renderer classes carrying {@code nativeid:J}. */
    public static final Set<String> SW3D_CLASSES = Set.of("da", "ha", "i", "ia", "k", "ka", "n",
            "na", "p", "qa", "ra", "s", "sa", "za");

    /** Native-bearing client classes in the {@code jaggl} and {@code jagmisc} packages. */
    public static final Set<String> JAGGL_AND_JAGMISC_NATIVE_CLASSES = Set.of("jaggl/OpenGL",
            "jaggl/memory/NativeHeap", "jaggl/memory/NativeStream", "jagex3/jagmisc/jagmisc");

    /** All 18 native-bearing client classes. */
    public static final Set<String> CLIENT_NATIVE_CLASSES = union(SW3D_CLASSES,
            JAGGL_AND_JAGMISC_NATIVE_CLASSES);

    /** All ABI-protected client classes including {@code jaggl/memory/NativeBuffer}. */
    public static final Set<String> PROTECTED_CLIENT_CLASSES = union(CLIENT_NATIVE_CLASSES,
            Set.of("jaggl/memory/NativeBuffer"));

    /** Classes carrying a JNI {@code peer:J} handle field. */
    public static final Set<String> PEER_FIELD_CLASSES = Set.of("jaggl/OpenGL",
            "jaggl/memory/NativeHeap");

    /** Viewer native advert class carrying 4 native methods. */
    public static final String VIEWER_BROWSER_CONTROL_CLASS = "nativeadvert/browsercontrol";

    /** The 4 non-native {@code qa} Java callback methods invoked directly by {@code sw3d}. */
    public static final Set<MethodSignature> QA_JNI_CALLBACKS = Set.of(
            new MethodSignature("R", "(S)Z"), new MethodSignature("sa", "(S)Z"),
            new MethodSignature("ha", "()V"), new MethodSignature("SA", "()Ljava/lang/Object;"));

    /** The 4 native methods declared on {@code appletviewer!nativeadvert/browsercontrol}. */
    public static final Set<MethodSignature> VIEWER_BROWSER_CONTROL_NATIVES = Set.of(
            new MethodSignature("browsercontrol0", "(Ljava/awt/Canvas;Ljava/lang/String;)Z"),
            new MethodSignature("navigate0", "(Ljava/lang/String;)V"),
            new MethodSignature("resize0", "(II)V"), new MethodSignature("destroy0", "()V"));

    /**
     * Exact method name and JVM descriptor pair.
     *
     * @param name JVM method name
     * @param descriptor JVM method descriptor
     */
    public record MethodSignature(String name,
            String descriptor) implements Comparable<MethodSignature> {

        /** {@inheritDoc} */
        @Override
        public int compareTo(MethodSignature other) {
            int cmp = this.name.compareTo(other.name);
            return cmp != 0 ? cmp : this.descriptor.compareTo(other.descriptor);
        }
    }

    /**
     * Snapshot of an individual declared native method captured before bytecode transformations.
     *
     * @param library owning component library
     * @param owner JVM internal owner class name
     * @param name method name
     * @param descriptor JVM method descriptor
     * @param isStatic whether {@code ACC_STATIC} is set
     */
    public record NativeMethodRecord(String library, String owner, String name, String descriptor,
            boolean isStatic) {
    }

    /**
     * Immutable pre-transform baseline snapshot verified after every bytecode transformation pass.
     *
     * @param nativeMethods all captured native methods keyed by
     *            {@code library!owner.name descriptor}
     * @param clientNativeClassCount count of native-bearing client classes present in the model
     * @param clientNativeMethodCount count of client native methods present in the model
     * @param viewerNativeMethodCount count of viewer native methods present in the model
     */
    public record Snapshot(Map<String, NativeMethodRecord> nativeMethods,
            int clientNativeClassCount, int clientNativeMethodCount, int viewerNativeMethodCount) {
    }

    /** Unchecked exception thrown when {@link #verifyOrThrow(BytecodeModel, Snapshot)} fails. */
    public static final class ViolationException extends IllegalStateException {

        private static final long serialVersionUID = 1L;

        private final List<NativeAbiViolation> violations;

        /**
         * Constructs an exception containing all detected JNI ABI violations.
         *
         * @param violations non-empty list of violations
         */
        public ViolationException(List<NativeAbiViolation> violations) {
            super(buildSummary(violations));
            this.violations = List.copyOf(violations);
        }

        /**
         * Returns the immutable list of detected JNI ABI violations.
         *
         * @return violation list
         */
        public List<NativeAbiViolation> violations() {
            return this.violations;
        }

        private static String buildSummary(List<NativeAbiViolation> violations) {
            StringBuilder builder = new StringBuilder();
            builder.append("Native ABI guard failed with ").append(violations.size())
                    .append(" violation(s):");
            int limit = Math.min(violations.size(), 10);
            for (int index = 0; index < limit; index++) {
                NativeAbiViolation violation = violations.get(index);
                builder.append(" [").append(violation.library()).append('!')
                        .append(violation.className());
                if (!violation.member().isEmpty()) {
                    builder.append('.').append(violation.member());
                }
                builder.append(": ").append(violation.message()).append(']');
            }
            return builder.toString();
        }
    }

    /** Creates a new revision 592 native ABI guard instance. */
    public NativeAbiGuard() {
    }

    /**
     * Captures the baseline native ABI snapshot from {@code model} prior to transformation.
     *
     * @param model pre-transform bytecode model
     * @return baseline native ABI snapshot
     */
    public Snapshot capture(BytecodeModel model) {
        Objects.requireNonNull(model, "model");
        Map<String, NativeMethodRecord> records = new LinkedHashMap<>();
        Set<String> clientNativeClassesFound = new TreeSet<>();
        int clientNativeMethods = 0;
        int viewerNativeMethods = 0;

        for (Library library : model.libraries()) {
            for (ClassEntry entry : library.entries()) {
                ClassNode node = entry.classNode();
                for (MethodNode method : node.methods) {
                    if ((method.access & Opcodes.ACC_NATIVE) != 0) {
                        boolean isStatic = (method.access & Opcodes.ACC_STATIC) != 0;
                        String key = keyOf(library.name(), node.name, method.name, method.desc);
                        records.put(key, new NativeMethodRecord(library.name(), node.name,
                                method.name, method.desc, isStatic));
                        if (BytecodeModel.LIB_CLIENT.equals(library.name())) {
                            clientNativeClassesFound.add(node.name);
                            clientNativeMethods++;
                        } else if (BytecodeModel.LIB_APPLETVIEWER.equals(library.name())) {
                            viewerNativeMethods++;
                        }
                    }
                }
            }
        }

        return new Snapshot(Collections.unmodifiableMap(records), clientNativeClassesFound.size(),
                clientNativeMethods, viewerNativeMethods);
    }

    /**
     * Verifies {@code model} against both its pre-transform {@code baseline} and the pinned
     * revision 592 JNI contract (18 client classes / 363 native methods, 4 {@code qa} callbacks,
     * {@code nativeid:J}/{@code peer:J} fields, and 4 {@code nativeadvert/browsercontrol} methods).
     *
     * @param model transformed bytecode model
     * @param baseline pre-transform snapshot captured by {@link #capture(BytecodeModel)}
     * @return immutable list of detected violations (empty when compliant)
     */
    public List<NativeAbiViolation> verify(BytecodeModel model, Snapshot baseline) {
        Objects.requireNonNull(model, "model");
        Objects.requireNonNull(baseline, "baseline");
        List<NativeAbiViolation> violations = new ArrayList<>();

        for (NativeMethodRecord expected : baseline.nativeMethods().values()) {
            Optional<Library> library = model.findLibrary(expected.library());
            if (library.isEmpty()) {
                violations.add(new NativeAbiViolation(expected.library(), expected.owner(),
                        expected.name() + expected.descriptor(),
                        "Library removed during transformation."));
                continue;
            }
            Optional<ClassEntry> classEntry = library.get().find(expected.owner());
            if (classEntry.isEmpty()) {
                violations.add(new NativeAbiViolation(expected.library(), expected.owner(),
                        expected.name() + expected.descriptor(),
                        "Protected native-bearing class was renamed or removed."));
                continue;
            }
            MethodNode found = findMethod(classEntry.get().classNode(), expected.name(),
                    expected.descriptor());
            if (found == null) {
                violations.add(new NativeAbiViolation(expected.library(), expected.owner(),
                        expected.name() + expected.descriptor(),
                        "Protected native method missing or signature altered."));
                continue;
            }
            if ((found.access & Opcodes.ACC_NATIVE) == 0) {
                violations.add(new NativeAbiViolation(expected.library(), expected.owner(),
                        expected.name() + expected.descriptor(),
                        "Protected native method lost ACC_NATIVE modifier."));
            }
            boolean isStatic = (found.access & Opcodes.ACC_STATIC) != 0;
            if (isStatic != expected.isStatic()) {
                violations.add(new NativeAbiViolation(expected.library(), expected.owner(),
                        expected.name() + expected.descriptor(),
                        "Protected native method changed ACC_STATIC modifier."));
            }
        }

        verifyClientContracts(model, baseline, violations);
        verifyViewerContracts(model, violations);
        return List.copyOf(violations);
    }

    /**
     * Verifies {@code model} against {@code baseline} and throws {@link ViolationException} if any
     * JNI ABI contract is broken.
     *
     * @param model transformed bytecode model
     * @param baseline pre-transform snapshot
     * @throws ViolationException when one or more ABI violations are detected
     */
    public void verifyOrThrow(BytecodeModel model, Snapshot baseline) {
        List<NativeAbiViolation> violations = verify(model, baseline);
        if (!violations.isEmpty()) {
            throw new ViolationException(violations);
        }
    }

    /**
     * Reports whether a class name is pinned by the revision 592 JNI ABI contract.
     *
     * @param library component library name
     * @param internalName JVM internal class name
     * @return {@code true} if the class binary name must remain immutable
     */
    public boolean isProtectedClass(String library, String internalName) {
        if (BytecodeModel.LIB_CLIENT.equals(library)) {
            return PROTECTED_CLIENT_CLASSES.contains(internalName);
        }
        if (BytecodeModel.LIB_APPLETVIEWER.equals(library)) {
            return VIEWER_BROWSER_CONTROL_CLASS.equals(internalName);
        }
        return false;
    }

    /**
     * Reports whether a method is pinned by the revision 592 JNI ABI contract (native methods or
     * {@code qa} JNI callbacks).
     *
     * @param library component library name
     * @param internalName JVM internal owner name
     * @param methodName method name
     * @param descriptor JVM method descriptor
     * @param access method access flags
     * @return {@code true} if the method name and descriptor must remain immutable
     */
    public boolean isProtectedMethod(String library, String internalName, String methodName,
            String descriptor, int access) {
        if ((access & Opcodes.ACC_NATIVE) != 0) {
            return true;
        }
        if (BytecodeModel.LIB_CLIENT.equals(library) && "qa".equals(internalName)) {
            return QA_JNI_CALLBACKS.contains(new MethodSignature(methodName, descriptor));
        }
        return false;
    }

    /**
     * Reports whether a field is a pinned JNI handle ({@code nativeid:J} or {@code peer:J}).
     *
     * @param library component library name
     * @param internalName JVM internal owner name
     * @param fieldName field name
     * @param descriptor JVM field descriptor
     * @return {@code true} if the field name and type must remain immutable
     */
    public boolean isProtectedField(String library, String internalName, String fieldName,
            String descriptor) {
        if (!BytecodeModel.LIB_CLIENT.equals(library) || !"J".equals(descriptor)) {
            return false;
        }
        if ("nativeid".equals(fieldName) && SW3D_CLASSES.contains(internalName)) {
            return true;
        }
        return "peer".equals(fieldName) && PEER_FIELD_CLASSES.contains(internalName);
    }

    /**
     * Collects all non-JDK internal class names appearing as parameter or return types in any
     * {@code native} method descriptor within {@code libraryName} of {@code model}. Renaming any of
     * these classes would mutate a native method's JVM descriptor and break JNI bindings.
     *
     * @param model bytecode model to scan
     * @param libraryName component library name to inspect
     * @return immutable sorted set of internal class names pinned by native descriptors
     */
    public Set<String> collectNativeDescriptorTypes(BytecodeModel model, String libraryName) {
        Objects.requireNonNull(model, "model");
        Objects.requireNonNull(libraryName, "libraryName");
        Optional<Library> libraryOpt = model.findLibrary(libraryName);
        if (libraryOpt.isEmpty()) {
            return Set.of();
        }
        Set<String> pinned = new TreeSet<>();
        for (ClassEntry entry : libraryOpt.get().entries()) {
            for (MethodNode method : entry.classNode().methods) {
                if ((method.access & Opcodes.ACC_NATIVE) == 0) {
                    continue;
                }
                collectDescriptorType(Type.getReturnType(method.desc), pinned);
                for (Type argType : Type.getArgumentTypes(method.desc)) {
                    collectDescriptorType(argType, pinned);
                }
            }
        }
        return Collections.unmodifiableSet(pinned);
    }

    private static void collectDescriptorType(Type type, Set<String> target) {
        Type base = type;
        while (base.getSort() == Type.ARRAY) {
            base = base.getElementType();
        }
        if (base.getSort() == Type.OBJECT) {
            String internalName = base.getInternalName();
            if (!internalName.startsWith("java/") && !internalName.startsWith("javax/")
                    && !internalName.startsWith("org/open592/")) {
                target.add(internalName);
            }
        }
    }

    private void verifyClientContracts(BytecodeModel model, Snapshot baseline,
            List<NativeAbiViolation> violations) {
        Optional<Library> clientOpt = model.findLibrary(BytecodeModel.LIB_CLIENT);
        if (clientOpt.isEmpty()) {
            return;
        }
        Library client = clientOpt.get();

        if (baseline.clientNativeClassCount() == EXPECTED_CLIENT_NATIVE_CLASS_COUNT
                && baseline.clientNativeMethodCount() != EXPECTED_CLIENT_NATIVE_METHOD_COUNT) {
            violations.add(new NativeAbiViolation(BytecodeModel.LIB_CLIENT, "*", "",
                    "Expected " + EXPECTED_CLIENT_NATIVE_METHOD_COUNT
                            + " client native methods across 18 classes but baseline captured "
                            + baseline.clientNativeMethodCount() + "."));
        }

        for (String sw3dClass : SW3D_CLASSES) {
            client.find(sw3dClass).ifPresent(entry -> verifyRequiredField(BytecodeModel.LIB_CLIENT,
                    entry.classNode(), "nativeid", "J", violations));
        }

        for (String peerClass : PEER_FIELD_CLASSES) {
            client.find(peerClass).ifPresent(entry -> verifyRequiredField(BytecodeModel.LIB_CLIENT,
                    entry.classNode(), "peer", "J", violations));
        }

        client.find("qa").ifPresent(qaEntry -> {
            ClassNode qaNode = qaEntry.classNode();
            for (MethodSignature callback : QA_JNI_CALLBACKS) {
                if (findMethod(qaNode, callback.name(), callback.descriptor()) == null) {
                    violations.add(new NativeAbiViolation(BytecodeModel.LIB_CLIENT, "qa",
                            callback.name() + callback.descriptor(),
                            "Required sw3d JNI callback method on qa is missing."));
                }
            }
        });
    }

    private void verifyViewerContracts(BytecodeModel model, List<NativeAbiViolation> violations) {
        Optional<Library> viewerOpt = model.findLibrary(BytecodeModel.LIB_APPLETVIEWER);
        if (viewerOpt.isEmpty()) {
            return;
        }
        viewerOpt.get().find(VIEWER_BROWSER_CONTROL_CLASS).ifPresent(entry -> {
            ClassNode node = entry.classNode();
            for (MethodSignature requiredNative : VIEWER_BROWSER_CONTROL_NATIVES) {
                MethodNode found = findMethod(node, requiredNative.name(),
                        requiredNative.descriptor());
                if (found == null || (found.access & Opcodes.ACC_NATIVE) == 0) {
                    violations.add(new NativeAbiViolation(BytecodeModel.LIB_APPLETVIEWER,
                            VIEWER_BROWSER_CONTROL_CLASS,
                            requiredNative.name() + requiredNative.descriptor(),
                            "Required nativeadvert/browsercontrol native method missing."));
                }
            }
        });
    }

    private static void verifyRequiredField(String library, ClassNode node, String fieldName,
            String fieldDesc, List<NativeAbiViolation> violations) {
        FieldNode field = findField(node, fieldName, fieldDesc);
        if (field == null) {
            violations.add(new NativeAbiViolation(library, node.name, fieldName + ":" + fieldDesc,
                    "Required JNI handle field is missing or altered."));
        }
    }

    private static MethodNode findMethod(ClassNode node, String name, String descriptor) {
        for (MethodNode method : node.methods) {
            if (name.equals(method.name) && descriptor.equals(method.desc)) {
                return method;
            }
        }
        return null;
    }

    private static FieldNode findField(ClassNode node, String name, String descriptor) {
        for (FieldNode field : node.fields) {
            if (name.equals(field.name) && descriptor.equals(field.desc)) {
                return field;
            }
        }
        return null;
    }

    private static String keyOf(String library, String owner, String name, String descriptor) {
        return library + "!" + owner + "." + name + descriptor;
    }

    private static Set<String> union(Set<String> first, Set<String> second) {
        Set<String> merged = new TreeSet<>(first);
        merged.addAll(second);
        return Collections.unmodifiableSet(merged);
    }
}
