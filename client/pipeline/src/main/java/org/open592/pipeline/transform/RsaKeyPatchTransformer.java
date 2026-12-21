package org.open592.pipeline.transform;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.LdcInsnNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.open592.pipeline.model.BytecodeModel;
import org.open592.pipeline.model.ClassEntry;
import org.open592.pipeline.model.Library;
import org.open592.runtime.platform.ClientLaunchConfig;

/**
 * Replaces the original 2010 revision 592 RSA public exponent ({@code ed.L}) and modulus
 * ({@code pn.g}) decimal string constants passed to {@code new BigInteger(String)} when custom RSA
 * parameters are configured in {@link ClientLaunchConfig}.
 */
public final class RsaKeyPatchTransformer implements BytecodeTransformer {

    /** Stable identifier for this transformer. */
    public static final String ID = "protocol.rsa-key";

    /** Original 2010 revision 592 RSA public exponent decimal string in {@code ed.<clinit>}. */
    public static final String ORIGINAL_EXPONENT = "58778699976184461502525193738213253649000149147835990136706041084440742975821";

    /** Original 2010 revision 592 RSA modulus decimal string in {@code pn.<clinit>}. */
    public static final String ORIGINAL_MODULUS = "7162900525229798032761816791230527296329313291232324290237849263501208207972894053929065636522363163621000728841182238772712427862772219676577293600221789";

    /** Creates a new RSA key patch transformer. */
    public RsaKeyPatchTransformer() {
    }

    /** {@inheritDoc} */
    @Override
    public String id() {
        return ID;
    }

    /** {@inheritDoc} */
    @Override
    public String description() {
        return "Replaces the 2010 revision 592 RSA public exponent and modulus constants with"
                + " configured server key parameters.";
    }

    /** {@inheritDoc} */
    @Override
    public TransformResult transform(BytecodeModel model, TransformContext context) {
        Objects.requireNonNull(model, "model");
        Objects.requireNonNull(context, "context");

        ClientLaunchConfig config = context.launchConfig();
        String targetExponent = config.rsaPublicExponent().orElse(null);
        String targetModulus = config.rsaModulus().orElse(null);

        int visited = 0;
        int sitesPatched = 0;
        List<String> modified = new ArrayList<>();

        for (Library library : model.libraries()) {
            for (ClassEntry entry : library.entries()) {
                visited++;
                if (targetExponent == null && targetModulus == null) {
                    continue;
                }
                int hits = patchClass(entry.classNode(), targetExponent, targetModulus);
                if (hits > 0) {
                    sitesPatched += hits;
                    modified.add(entry.qualifiedId());
                }
            }
        }

        return new TransformResult(ID, visited, modified.size(), sitesPatched, modified);
    }

    private static int patchClass(ClassNode classNode, String targetExponent,
            String targetModulus) {
        int hits = 0;
        for (MethodNode method : classNode.methods) {
            for (AbstractInsnNode insn = method.instructions.getFirst(); insn != null; insn = insn
                    .getNext()) {
                if (!(insn instanceof LdcInsnNode ldc) || !(ldc.cst instanceof String literal)) {
                    continue;
                }
                if (!isBigIntegerStringConstructorNext(ldc)) {
                    continue;
                }
                if (targetExponent != null && ORIGINAL_EXPONENT.equals(literal)) {
                    ldc.cst = targetExponent;
                    hits++;
                } else if (targetModulus != null && ORIGINAL_MODULUS.equals(literal)) {
                    ldc.cst = targetModulus;
                    hits++;
                }
            }
        }
        return hits;
    }

    private static boolean isBigIntegerStringConstructorNext(AbstractInsnNode insn) {
        AbstractInsnNode next = insn.getNext();
        while (next != null && (next.getType() == AbstractInsnNode.LINE
                || next.getType() == AbstractInsnNode.FRAME)) {
            next = next.getNext();
        }
        return next instanceof MethodInsnNode call && call.getOpcode() == Opcodes.INVOKESPECIAL
                && "java/math/BigInteger".equals(call.owner) && "<init>".equals(call.name)
                && "(Ljava/lang/String;)V".equals(call.desc);
    }
}
