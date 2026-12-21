package org.open592.runtime.pack200;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;

final class Pack200SegmentDecoder {

    private static final int PACK200_MAGIC = 0xCAFED00D;
    private static final int EXPECTED_MAJOR = 150;
    private static final int EXPECTED_MINOR = 7;

    private static final int OPT_HAVE_SPECIAL_FORMATS = 1 << 0;
    private static final int OPT_HAVE_CP_NUMBERS = 1 << 1;
    private static final int OPT_HAVE_ALL_CODE_FLAGS = 1 << 2;
    private static final int OPT_HAVE_FILE_HEADERS = 1 << 4;
    private static final int OPT_HAVE_FILE_MODTIME = 1 << 6;
    private static final int OPT_HAVE_FILE_OPTIONS = 1 << 7;
    private static final int OPT_HAVE_FILE_SIZE_HI = 1 << 8;
    private static final int OPT_HAVE_CLASS_FLAGS_HI = 1 << 9;
    private static final int OPT_HAVE_FIELD_FLAGS_HI = 1 << 10;
    private static final int OPT_HAVE_METHOD_FLAGS_HI = 1 << 11;
    private static final int OPT_HAVE_CODE_FLAGS_HI = 1 << 12;

    private static final int CTX_CLASS = 0;
    private static final int CTX_FIELD = 1;
    private static final int CTX_METHOD = 2;
    private static final int CTX_CODE = 3;

    private static final int OP_BIPUSH = 16;
    private static final int OP_SIPUSH = 17;
    private static final int OP_LDC = 18;
    private static final int OP_LDC_W = 19;
    private static final int OP_LDC2_W = 20;
    private static final int OP_ALOAD_0 = 42;
    private static final int OP_IINC = 132;
    private static final int OP_RET = 169;
    private static final int OP_TABLESWITCH = 170;
    private static final int OP_LOOKUPSWITCH = 171;
    private static final int OP_GETSTATIC = 178;
    private static final int OP_PUTSTATIC = 179;
    private static final int OP_GETFIELD = 180;
    private static final int OP_PUTFIELD = 181;
    private static final int OP_INVOKEVIRTUAL = 182;
    private static final int OP_INVOKESPECIAL = 183;
    private static final int OP_INVOKESTATIC = 184;
    private static final int OP_INVOKEINTERFACE = 185;
    private static final int OP_NEW = 187;
    private static final int OP_NEWARRAY = 188;
    private static final int OP_ANEWARRAY = 189;
    private static final int OP_CHECKCAST = 192;
    private static final int OP_INSTANCEOF = 193;
    private static final int OP_WIDE = 196;
    private static final int OP_MULTIANEWARRAY = 197;
    private static final int OP_IFNULL = 198;
    private static final int OP_IFNONNULL = 199;
    private static final int OP_GOTO_W = 200;
    private static final int OP_JSR_W = 201;
    private static final int OP_REF_ESCAPE = 253;
    private static final int OP_BYTE_ESCAPE = 254;
    private static final int OP_END_MARKER = 255;

    private record AttrDef(int context, int index, String name, String layout) {
    }

    private record InnerClassDef(int thisClassIdx, int flags, String outerClass, String innerName) {
    }

    private static final class RawInstruction {

        static final int KIND_SIMPLE = 0;
        static final int KIND_BYTE = 1;
        static final int KIND_SHORT = 2;
        static final int KIND_LOCAL = 3;
        static final int KIND_IINC = 4;
        static final int KIND_WIDE_LOCAL = 5;
        static final int KIND_WIDE_IINC = 6;
        static final int KIND_BRANCH2 = 7;
        static final int KIND_BRANCH4 = 8;
        static final int KIND_TABLESWITCH = 9;
        static final int KIND_LOOKUPSWITCH = 10;
        static final int KIND_LDC_STRING = 11;
        static final int KIND_LDC_INT = 12;
        static final int KIND_LDC_FLOAT = 13;
        static final int KIND_LDC_CLASS = 14;
        static final int KIND_LDC_LONG = 15;
        static final int KIND_LDC_DOUBLE = 16;
        static final int KIND_FIELD = 17;
        static final int KIND_METHOD = 18;
        static final int KIND_IMETHOD = 19;
        static final int KIND_CLASS = 20;
        static final int KIND_MULTIANEWARRAY = 21;
        static final int KIND_ALOAD0_FIELD = 22;
        static final int KIND_ALOAD0_METHOD = 23;
        static final int KIND_RAW_BYTES = 24;

        private final int kind;
        private final int opcode;
        private final int subOpcode;
        private final int byteOffset;
        private final int instrIndex;
        private final int intArg1;
        private final int intArg2;
        private final int[] extraInts;
        private final byte[] rawBytes;

        RawInstruction(int kind, int opcode, int subOpcode, int byteOffset, int instrIndex,
                int intArg1, int intArg2, int[] extraInts, byte[] rawBytes) {
            this.kind = kind;
            this.opcode = opcode;
            this.subOpcode = subOpcode;
            this.byteOffset = byteOffset;
            this.instrIndex = instrIndex;
            this.intArg1 = intArg1;
            this.intArg2 = intArg2;
            this.extraInts = extraInts;
            this.rawBytes = rawBytes;
        }

        int kind() {
            return kind;
        }

        int opcode() {
            return opcode;
        }

        int subOpcode() {
            return subOpcode;
        }

        int byteOffset() {
            return byteOffset;
        }

        int instrIndex() {
            return instrIndex;
        }

        int intArg1() {
            return intArg1;
        }

        int intArg2() {
            return intArg2;
        }

        int[] extraInts() {
            return extraInts;
        }

        byte[] rawBytes() {
            return rawBytes;
        }
    }

    private static final class DecodedCodePlan {

        private final int maxStack;
        private final int maxLocals;
        private final List<RawInstruction> instructions;
        private final int[] boundaryOffsets;
        private final int codeLength;
        private final int handlerStartIdx;
        private final int handlerCount;
        private final long codeFlags;
        private final int lntStartIdx;
        private final int lntCount;
        private final int lvtStartIdx;
        private final int lvtCount;
        private final int lvttStartIdx;
        private final int lvttCount;

        DecodedCodePlan(int maxStack, int maxLocals, List<RawInstruction> instructions,
                int[] boundaryOffsets, int codeLength, int handlerStartIdx, int handlerCount,
                long codeFlags, int lntStartIdx, int lntCount, int lvtStartIdx, int lvtCount,
                int lvttStartIdx, int lvttCount) {
            this.maxStack = maxStack;
            this.maxLocals = maxLocals;
            this.instructions = instructions;
            this.boundaryOffsets = boundaryOffsets;
            this.codeLength = codeLength;
            this.handlerStartIdx = handlerStartIdx;
            this.handlerCount = handlerCount;
            this.codeFlags = codeFlags;
            this.lntStartIdx = lntStartIdx;
            this.lntCount = lntCount;
            this.lvtStartIdx = lvtStartIdx;
            this.lvtCount = lvtCount;
            this.lvttStartIdx = lvttStartIdx;
            this.lvttCount = lvttCount;
        }

        int maxStack() {
            return maxStack;
        }

        int maxLocals() {
            return maxLocals;
        }

        List<RawInstruction> instructions() {
            return instructions;
        }

        int[] boundaryOffsets() {
            return boundaryOffsets;
        }

        int codeLength() {
            return codeLength;
        }

        int handlerStartIdx() {
            return handlerStartIdx;
        }

        int handlerCount() {
            return handlerCount;
        }

        long codeFlags() {
            return codeFlags;
        }

        int lntStartIdx() {
            return lntStartIdx;
        }

        int lntCount() {
            return lntCount;
        }

        int lvtStartIdx() {
            return lvtStartIdx;
        }

        int lvtCount() {
            return lvtCount;
        }

        int lvttStartIdx() {
            return lvttStartIdx;
        }

        int lvttCount() {
            return lvttCount;
        }
    }

    private static final class BytecodeBands {

        final byte[] codes;
        final int[] caseCount;
        final int[] caseValue;
        final int[] bytes;
        final int[] shorts;
        final int[] locals;
        final int[] labels;
        final int[] intRefs;
        final int[] floatRefs;
        final int[] longRefs;
        final int[] doubleRefs;
        final int[] stringRefs;
        final int[] classRefs;
        final int[] fieldRefs;
        final int[] methodRefs;
        final int[] imethodRefs;
        final int[] thisFields;
        final int[] superFields;
        final int[] thisMethods;
        final int[] superMethods;
        final int[] initRefs;
        final int[] escSizes;
        final int[] escBytes;

        int codePos;
        int caseCountPos;
        int caseValuePos;
        int bytePos;
        int shortPos;
        int localPos;
        int labelPos;
        int intRefPos;
        int floatRefPos;
        int longRefPos;
        int doubleRefPos;
        int stringRefPos;
        int classRefPos;
        int fieldRefPos;
        int methodRefPos;
        int imethodRefPos;
        int thisFieldPos;
        int superFieldPos;
        int thisMethodPos;
        int superMethodPos;
        int initRefPos;
        int escSizePos;
        int escBytePos;

        BytecodeBands(byte[] codes, int[] caseCount, int[] caseValue, int[] bytes, int[] shorts,
                int[] locals, int[] labels, int[] intRefs, int[] floatRefs, int[] longRefs,
                int[] doubleRefs, int[] stringRefs, int[] classRefs, int[] fieldRefs,
                int[] methodRefs, int[] imethodRefs, int[] thisFields, int[] superFields,
                int[] thisMethods, int[] superMethods, int[] initRefs, int[] escSizes,
                int[] escBytes) {
            this.codes = codes;
            this.caseCount = caseCount;
            this.caseValue = caseValue;
            this.bytes = bytes;
            this.shorts = shorts;
            this.locals = locals;
            this.labels = labels;
            this.intRefs = intRefs;
            this.floatRefs = floatRefs;
            this.longRefs = longRefs;
            this.doubleRefs = doubleRefs;
            this.stringRefs = stringRefs;
            this.classRefs = classRefs;
            this.fieldRefs = fieldRefs;
            this.methodRefs = methodRefs;
            this.imethodRefs = imethodRefs;
            this.thisFields = thisFields;
            this.superFields = superFields;
            this.thisMethods = thisMethods;
            this.superMethods = superMethods;
            this.initRefs = initRefs;
            this.escSizes = escSizes;
            this.escBytes = escBytes;
        }
    }

    private Pack200SegmentDecoder() {
    }

    static void decodeSegment(byte[] stream, int[] posRef, Map<String, byte[]> classesOut)
            throws IOException {
        BandReader reader = new BandReader(stream, posRef);

        int magic = reader.readRawIntBigEndian();
        if (magic != PACK200_MAGIC) {
            throw new IOException("Expected Pack200 segment magic 0xCAFED00D, got 0x"
                    + Integer.toHexString(magic));
        }

        int minorVersion = reader.readHeaderUnsigned5();
        int majorVersion = reader.readHeaderUnsigned5();
        if (majorVersion != EXPECTED_MAJOR || minorVersion != EXPECTED_MINOR) {
            throw new IOException(
                    "Unsupported Pack200 archive version: " + majorVersion + "." + minorVersion);
        }

        int options = reader.readHeaderUnsigned5();
        boolean haveSpecialFormats = (options & OPT_HAVE_SPECIAL_FORMATS) != 0;
        boolean haveCpNumbers = (options & OPT_HAVE_CP_NUMBERS) != 0;
        boolean haveAllCodeFlags = (options & OPT_HAVE_ALL_CODE_FLAGS) != 0;
        boolean haveFileHeaders = (options & OPT_HAVE_FILE_HEADERS) != 0;
        boolean haveFileModtime = (options & OPT_HAVE_FILE_MODTIME) != 0;
        boolean haveFileOptions = (options & OPT_HAVE_FILE_OPTIONS) != 0;
        boolean haveFileSizeHi = (options & OPT_HAVE_FILE_SIZE_HI) != 0;
        boolean haveClassFlagsHi = (options & OPT_HAVE_CLASS_FLAGS_HI) != 0;
        boolean haveFieldFlagsHi = (options & OPT_HAVE_FIELD_FLAGS_HI) != 0;
        boolean haveMethodFlagsHi = (options & OPT_HAVE_METHOD_FLAGS_HI) != 0;
        boolean haveCodeFlagsHi = (options & OPT_HAVE_CODE_FLAGS_HI) != 0;

        long expectedSegmentEnd = -1L;
        int fileCount = 0;
        if (haveFileHeaders) {
            long sizeHi = reader.readHeaderUnsigned5Long();
            long sizeLo = reader.readHeaderUnsigned5Long();
            expectedSegmentEnd = reader.position() + ((sizeHi << 32) | (sizeLo & 0xFFFFFFFFL));
            reader.readHeaderUnsigned5();
            reader.readHeaderUnsigned5();
            fileCount = reader.readHeaderUnsigned5();
        }

        int bandHeadersSize = 0;
        int attrDefinitionCount = 0;
        if (haveSpecialFormats) {
            bandHeadersSize = reader.readHeaderUnsigned5();
            attrDefinitionCount = reader.readHeaderUnsigned5();
        }

        int cpUtf8Count = reader.readHeaderUnsigned5();
        int cpIntCount = haveCpNumbers ? reader.readHeaderUnsigned5() : 0;
        int cpFloatCount = haveCpNumbers ? reader.readHeaderUnsigned5() : 0;
        int cpLongCount = haveCpNumbers ? reader.readHeaderUnsigned5() : 0;
        int cpDoubleCount = haveCpNumbers ? reader.readHeaderUnsigned5() : 0;
        int cpStringCount = reader.readHeaderUnsigned5();
        int cpClassCount = reader.readHeaderUnsigned5();
        int cpSignatureCount = reader.readHeaderUnsigned5();
        int cpDescrCount = reader.readHeaderUnsigned5();
        int cpFieldCount = reader.readHeaderUnsigned5();
        int cpMethodCount = reader.readHeaderUnsigned5();
        int cpImethodCount = reader.readHeaderUnsigned5();

        int icCount = reader.readHeaderUnsigned5();
        int defaultClassMinor = reader.readHeaderUnsigned5();
        int defaultClassMajor = reader.readHeaderUnsigned5();
        int classCount = reader.readHeaderUnsigned5();

        byte[] bandHeaders = bandHeadersSize > 0
                ? reader.readRawBytes(bandHeadersSize)
                : new byte[0];
        reader.setSpecialFormats(haveSpecialFormats, bandHeaders);

        SegmentConstantPool cp = SegmentConstantPool.decode(reader, cpUtf8Count, cpIntCount,
                cpFloatCount, cpLongCount, cpDoubleCount, cpStringCount, cpClassCount,
                cpSignatureCount, cpDescrCount, cpFieldCount, cpMethodCount, cpImethodCount);

        List<AttrDef> attrDefs = readAttrDefinitions(reader, cp, attrDefinitionCount);
        int[] reclaimedBitMasks = new int[4];
        List<List<AttrDef>> customAttrsByCtx = List.of(new ArrayList<>(), new ArrayList<>(),
                new ArrayList<>(), new ArrayList<>());
        for (AttrDef def : attrDefs) {
            if (!def.layout().isEmpty()) {
                throw new IOException("Unsupported non-empty custom attribute layout '"
                        + def.layout() + "' for attribute '" + def.name() + "'.");
            }
            if (def.index() >= 0 && def.index() < 16) {
                reclaimedBitMasks[def.context()] |= (1 << def.index());
            }
            customAttrsByCtx.get(def.context()).add(def);
        }

        List<InnerClassDef> globalInnerClasses = readInnerClassBands(reader, cp, icCount);

        int[] classThis = reader.readBand(classCount, BhsdCodec.DELTA5);
        int[] classSuper = reader.readBand(classCount, BhsdCodec.DELTA5);
        int[] classInterfaceCounts = reader.readBand(classCount, BhsdCodec.DELTA5);
        int[] classInterfaces = reader.readBand(sum(classInterfaceCounts), BhsdCodec.DELTA5);
        int[] classFieldCounts = reader.readBand(classCount, BhsdCodec.DELTA5);
        int[] classMethodCounts = reader.readBand(classCount, BhsdCodec.DELTA5);

        int totalFields = sum(classFieldCounts);
        int totalMethods = sum(classMethodCounts);

        int[] fieldDescr = reader.readBand(totalFields, BhsdCodec.DELTA5);
        long[] fieldFlags = readFlags(reader, totalFields, haveFieldFlagsHi);
        checkNoOverflowAttributes(fieldFlags, "field");
        int[] fieldConstVal = reader.readBand(countBit(fieldFlags, 17), BhsdCodec.UNSIGNED5);
        int[] fieldSig = reader.readBand(countBit(fieldFlags, 19), BhsdCodec.UNSIGNED5);
        checkUnsupportedBits(fieldFlags, (1L << 21) | (1L << 22), "field metadata");

        int[] methodDescr = reader.readBand(totalMethods, BhsdCodec.MDELTA5);
        long[] methodFlags = readFlags(reader, totalMethods, haveMethodFlagsHi);
        checkNoOverflowAttributes(methodFlags, "method");
        int[] methodExcCounts = reader.readBand(countBit(methodFlags, 18), BhsdCodec.UNSIGNED5);
        int[] methodExcClasses = reader.readBand(sum(methodExcCounts), BhsdCodec.UNSIGNED5);
        int[] methodSig = reader.readBand(countBit(methodFlags, 19), BhsdCodec.UNSIGNED5);
        checkUnsupportedBits(methodFlags,
                (1L << 21) | (1L << 22) | (1L << 23) | (1L << 24) | (1L << 25), "method metadata");

        long[] classFlags = readFlags(reader, classCount, haveClassFlagsHi);
        checkNoOverflowAttributes(classFlags, "class");
        int[] classSourceFile = reader.readBand(countBit(classFlags, 17), BhsdCodec.UNSIGNED5);
        int enclosingCount = countBit(classFlags, 18);
        int[] classEnclosingClass = reader.readBand(enclosingCount, BhsdCodec.UNSIGNED5);
        int[] classEnclosingMethod = reader.readBand(enclosingCount, BhsdCodec.UNSIGNED5);
        int[] classSig = reader.readBand(countBit(classFlags, 19), BhsdCodec.UNSIGNED5);
        checkUnsupportedBits(classFlags, (1L << 21) | (1L << 22), "class metadata");
        int[] classIcCounts = reader.readBand(countBit(classFlags, 23), BhsdCodec.UNSIGNED5);
        int totalClassIc = sum(classIcCounts);
        int[] classIcRc = reader.readBand(totalClassIc, BhsdCodec.UNSIGNED5);
        int[] classIcFlags = reader.readBand(totalClassIc, BhsdCodec.UNSIGNED5);
        int classIcExplicitCount = 0;
        for (int icFlag : classIcFlags) {
            if ((icFlag & 0x10000) != 0) {
                classIcExplicitCount++;
            }
        }
        int[] classIcOuter = reader.readBand(classIcExplicitCount, BhsdCodec.UNSIGNED5);
        int[] classIcName = reader.readBand(classIcExplicitCount, BhsdCodec.UNSIGNED5);
        int explicitVerCount = countBit(classFlags, 24);
        int[] classVerMinor = reader.readBand(explicitVerCount, BhsdCodec.UNSIGNED5);
        int[] classVerMajor = reader.readBand(explicitVerCount, BhsdCodec.UNSIGNED5);

        int codeCount = countBit(methodFlags, 17);
        int[] codeHeaders = reader.readBand(codeCount, BhsdCodec.BYTE1, false);
        int zeroHeaderCount = 0;
        for (int header : codeHeaders) {
            if (header == 0) {
                zeroHeaderCount++;
            }
        }
        int[] codeMaxStackBand = reader.readBand(zeroHeaderCount, BhsdCodec.UNSIGNED5);
        int[] codeMaxNaLocalsBand = reader.readBand(zeroHeaderCount, BhsdCodec.UNSIGNED5);
        int[] codeHandlerCountBand = reader.readBand(zeroHeaderCount, BhsdCodec.UNSIGNED5);

        int[] codeMaxStacks = new int[codeCount];
        int[] codeMaxNaLocals = new int[codeCount];
        int[] codeHandlerCounts = new int[codeCount];
        int zeroIdx = 0;
        int totalHandlers = 0;
        for (int i = 0; i < codeCount; i++) {
            int hdr = codeHeaders[i];
            if (hdr == 0) {
                codeMaxStacks[i] = codeMaxStackBand[zeroIdx];
                codeMaxNaLocals[i] = codeMaxNaLocalsBand[zeroIdx];
                codeHandlerCounts[i] = codeHandlerCountBand[zeroIdx];
                zeroIdx++;
            } else if (hdr <= 144) {
                codeMaxStacks[i] = (hdr - 1) % 12;
                codeMaxNaLocals[i] = (hdr - 1) / 12;
                codeHandlerCounts[i] = 0;
            } else if (hdr <= 208) {
                codeMaxStacks[i] = (hdr - 145) % 8;
                codeMaxNaLocals[i] = (hdr - 145) / 8;
                codeHandlerCounts[i] = 1;
            } else {
                codeMaxStacks[i] = (hdr - 209) % 7;
                codeMaxNaLocals[i] = (hdr - 209) / 7;
                codeHandlerCounts[i] = 2;
            }
            totalHandlers += codeHandlerCounts[i];
        }

        int[] handlerStartP = reader.readBand(totalHandlers, BhsdCodec.BCI5);
        int[] handlerEndPo = reader.readBand(totalHandlers, BhsdCodec.BRANCH5);
        int[] handlerCatchPo = reader.readBand(totalHandlers, BhsdCodec.BRANCH5);
        int[] handlerClassRcn = reader.readBand(totalHandlers, BhsdCodec.UNSIGNED5);

        int codeFlagsCount = haveAllCodeFlags ? codeCount : zeroHeaderCount;
        long[] rawCodeFlags = readFlags(reader, codeFlagsCount, haveCodeFlagsHi);
        long[] codeFlags = new long[codeCount];
        if (haveAllCodeFlags) {
            System.arraycopy(rawCodeFlags, 0, codeFlags, 0, codeCount);
        } else {
            int zPos = 0;
            for (int i = 0; i < codeCount; i++) {
                if (codeHeaders[i] == 0) {
                    codeFlags[i] = rawCodeFlags[zPos++];
                }
            }
        }
        checkNoOverflowAttributes(codeFlags, "code");

        int[] lntCounts = reader.readBand(countBit(codeFlags, 1), BhsdCodec.UNSIGNED5);
        int lntTotal = sum(lntCounts);
        int[] lntBciP = reader.readBand(lntTotal, BhsdCodec.BCI5);
        int[] lntLines = reader.readBand(lntTotal, BhsdCodec.UNSIGNED5);

        int[] lvtCounts = reader.readBand(countBit(codeFlags, 2), BhsdCodec.UNSIGNED5);
        int lvtTotal = sum(lvtCounts);
        int[] lvtBciP = reader.readBand(lvtTotal, BhsdCodec.BCI5);
        int[] lvtSpanO = reader.readBand(lvtTotal, BhsdCodec.BRANCH5);
        int[] lvtNameRu = reader.readBand(lvtTotal, BhsdCodec.UNSIGNED5);
        int[] lvtTypeRs = reader.readBand(lvtTotal, BhsdCodec.UNSIGNED5);
        int[] lvtSlot = reader.readBand(lvtTotal, BhsdCodec.UNSIGNED5);

        int[] lvttCounts = reader.readBand(countBit(codeFlags, 3), BhsdCodec.UNSIGNED5);
        int lvttTotal = sum(lvttCounts);
        int[] lvttBciP = reader.readBand(lvttTotal, BhsdCodec.BCI5);
        int[] lvttSpanO = reader.readBand(lvttTotal, BhsdCodec.BRANCH5);
        int[] lvttNameRu = reader.readBand(lvttTotal, BhsdCodec.UNSIGNED5);
        int[] lvttTypeRs = reader.readBand(lvttTotal, BhsdCodec.UNSIGNED5);
        int[] lvttSlot = reader.readBand(lvttTotal, BhsdCodec.UNSIGNED5);

        BytecodeBands bcBands = readBytecodeBands(reader, codeCount);

        readAndSkipFileBands(reader, fileCount, haveFileSizeHi, haveFileModtime, haveFileOptions);
        reader.verifyBandHeadersConsumed();
        if (expectedSegmentEnd >= 0 && reader.position() != expectedSegmentEnd) {
            throw new IOException("Pack200 segment length mismatch: ended at " + reader.position()
                    + ", expected " + expectedSegmentEnd);
        }

        int ifaceCursor = 0;
        int fieldCursor = 0;
        int fieldConstValCursor = 0;
        int fieldSigCursor = 0;
        int methodCursor = 0;
        int methodExcCountCursor = 0;
        int methodExcClassCursor = 0;
        int methodSigCursor = 0;
        int classSfCursor = 0;
        int classEncCursor = 0;
        int classSigCursor = 0;
        int classIcCountCursor = 0;
        int classIcEntryCursor = 0;
        int classIcExplicitCursor = 0;
        int classVerCursor = 0;
        int codeCursor = 0;
        int handlerCursor = 0;
        int lntCountCursor = 0;
        int lntEntryCursor = 0;
        int lvtCountCursor = 0;
        int lvtEntryCursor = 0;
        int lvttCountCursor = 0;
        int lvttEntryCursor = 0;

        for (int c = 0; c < classCount; c++) {
            int thisClassIdx = classThis[c];
            int superClassIdx = classSuper[c];
            String thisClassName = cp.className(thisClassIdx);
            String superClassName = superClassIdx == thisClassIdx
                    ? null
                    : cp.className(superClassIdx);

            int ifaceCount = classInterfaceCounts[c];
            List<String> interfaces = new ArrayList<>(ifaceCount);
            for (int i = 0; i < ifaceCount; i++) {
                interfaces.add(cp.className(classInterfaces[ifaceCursor++]));
            }

            long cFlags = classFlags[c];
            int classAccessFlags = (int) (cFlags & 0xFFFFL) & ~reclaimedBitMasks[CTX_CLASS];
            int minorVer = defaultClassMinor;
            int majorVer = defaultClassMajor;
            if ((cFlags & (1L << 24)) != 0) {
                minorVer = classVerMinor[classVerCursor];
                majorVer = classVerMajor[classVerCursor];
                classVerCursor++;
            }

            int fCount = classFieldCounts[c];
            int mCount = classMethodCounts[c];

            DecodedCodePlan[] codePlans = new DecodedCodePlan[mCount];
            ClassFileWriter.ConstantPoolBuilder classCp = new ClassFileWriter.ConstantPoolBuilder();

            for (int m = 0; m < mCount; m++) {
                int mIdx = methodCursor + m;
                long mFlag = methodFlags[mIdx];
                if ((mFlag & (1L << 17)) == 0) {
                    continue;
                }
                int methodAccess = (int) (mFlag & 0xFFFFL) & ~reclaimedBitMasks[CTX_METHOD];
                boolean isStatic = (methodAccess & 0x0008) != 0;
                String mDesc = cp.descrType(methodDescr[mIdx]);
                int argSlots = countArgumentSlots(mDesc, isStatic);

                int cIdx = codeCursor++;
                int hStart = handlerCursor;
                int hCount = codeHandlerCounts[cIdx];
                handlerCursor += hCount;

                long cf = codeFlags[cIdx];
                int lntStart = lntEntryCursor;
                int lntCount = 0;
                if ((cf & (1L << 1)) != 0) {
                    lntCount = lntCounts[lntCountCursor++];
                    lntEntryCursor += lntCount;
                }
                int lvtStart = lvtEntryCursor;
                int lvtCount = 0;
                if ((cf & (1L << 2)) != 0) {
                    lvtCount = lvtCounts[lvtCountCursor++];
                    lvtEntryCursor += lvtCount;
                }
                int lvttStart = lvttEntryCursor;
                int lvttCount = 0;
                if ((cf & (1L << 3)) != 0) {
                    lvttCount = lvttCounts[lvttCountCursor++];
                    lvttEntryCursor += lvttCount;
                }

                codePlans[m] = decodeMethodBytecodePlan(bcBands, cp, classCp, thisClassIdx,
                        superClassIdx, codeMaxStacks[cIdx], codeMaxNaLocals[cIdx] + argSlots,
                        hStart, hCount, cf, lntStart, lntCount, lvtStart, lvtCount, lvttStart,
                        lvttCount);
            }

            classCp.finishPreAllocations();

            List<ClassFileWriter.FieldData> fields = new ArrayList<>(fCount);
            for (int f = 0; f < fCount; f++) {
                int fIdx = fieldCursor++;
                long fFlag = fieldFlags[fIdx];
                int fAccess = (int) (fFlag & 0xFFFFL) & ~reclaimedBitMasks[CTX_FIELD];
                int descrIdx = fieldDescr[fIdx];
                String fName = cp.descrName(descrIdx);
                String fDesc = cp.descrType(descrIdx);
                List<ClassFileWriter.AttributeData> fAttrs = new ArrayList<>();
                if ((fFlag & (1L << 17)) != 0) {
                    int valIdx = fieldConstVal[fieldConstValCursor++];
                    int cpIdx = internFieldConstantValue(cp, classCp, fDesc, valIdx);
                    fAttrs.add(new ClassFileWriter.AttributeData("ConstantValue",
                            ClassFileWriter.buildU2Attribute(cpIdx)));
                }
                if ((fFlag & (1L << 19)) != 0) {
                    String sig = cp.signature(fieldSig[fieldSigCursor++]);
                    fAttrs.add(new ClassFileWriter.AttributeData("Signature",
                            ClassFileWriter.buildU2Attribute(classCp.addUtf8(sig))));
                }
                if ((fFlag & (1L << 20)) != 0) {
                    fAttrs.add(new ClassFileWriter.AttributeData("Deprecated", new byte[0]));
                }
                appendCustomZeroLengthAttrs(fFlag, customAttrsByCtx.get(CTX_FIELD), fAttrs);
                fields.add(new ClassFileWriter.FieldData(fAccess, fName, fDesc, fAttrs));
            }

            List<ClassFileWriter.MethodData> methods = new ArrayList<>(mCount);
            for (int m = 0; m < mCount; m++) {
                int mIdx = methodCursor++;
                long mFlag = methodFlags[mIdx];
                int mAccess = (int) (mFlag & 0xFFFFL) & ~reclaimedBitMasks[CTX_METHOD];
                int descrIdx = methodDescr[mIdx];
                String mName = cp.descrName(descrIdx);
                String mDesc = cp.descrType(descrIdx);
                List<ClassFileWriter.AttributeData> mAttrs = new ArrayList<>();

                if (codePlans[m] != null) {
                    DecodedCodePlan plan = codePlans[m];
                    byte[] codeBytes = emitMethodBytecode(plan, cp, classCp);
                    List<ClassFileWriter.ExceptionHandler> handlers = new ArrayList<>(
                            plan.handlerCount());
                    for (int h = 0; h < plan.handlerCount(); h++) {
                        int hi = plan.handlerStartIdx() + h;
                        int startP = handlerStartP[hi];
                        int endP = startP + handlerEndPo[hi];
                        int catchP = endP + handlerCatchPo[hi];
                        int startPc = unrenumberBci(startP, plan.boundaryOffsets());
                        int endPc = unrenumberBci(endP, plan.boundaryOffsets());
                        int catchPc = unrenumberBci(catchP, plan.boundaryOffsets());
                        int clsRcn = handlerClassRcn[hi];
                        String catchType = clsRcn == 0 ? null : cp.className(clsRcn - 1);
                        handlers.add(new ClassFileWriter.ExceptionHandler(startPc, endPc, catchPc,
                                catchType));
                    }

                    List<ClassFileWriter.AttributeData> codeAttrs = new ArrayList<>();
                    if (plan.lntCount() > 0) {
                        List<ClassFileWriter.LineNumberEntry> lntEntries = new ArrayList<>(
                                plan.lntCount());
                        for (int i = 0; i < plan.lntCount(); i++) {
                            int idx = plan.lntStartIdx() + i;
                            int pc = unrenumberBci(lntBciP[idx], plan.boundaryOffsets());
                            lntEntries.add(new ClassFileWriter.LineNumberEntry(pc, lntLines[idx]));
                        }
                        codeAttrs.add(new ClassFileWriter.AttributeData("LineNumberTable",
                                ClassFileWriter.buildLineNumberTableAttribute(lntEntries)));
                    }
                    if (plan.lvtCount() > 0) {
                        List<ClassFileWriter.LocalVariableEntry> lvtEntries = new ArrayList<>(
                                plan.lvtCount());
                        for (int i = 0; i < plan.lvtCount(); i++) {
                            int idx = plan.lvtStartIdx() + i;
                            int startP = lvtBciP[idx];
                            int startPc = unrenumberBci(startP, plan.boundaryOffsets());
                            int endPc = unrenumberBci(startP + lvtSpanO[idx],
                                    plan.boundaryOffsets());
                            lvtEntries.add(new ClassFileWriter.LocalVariableEntry(startPc,
                                    endPc - startPc, cp.utf8(lvtNameRu[idx]),
                                    cp.signature(lvtTypeRs[idx]), lvtSlot[idx]));
                        }
                        codeAttrs.add(new ClassFileWriter.AttributeData("LocalVariableTable",
                                ClassFileWriter.buildLocalVariableTableAttribute(classCp,
                                        lvtEntries)));
                    }
                    if (plan.lvttCount() > 0) {
                        List<ClassFileWriter.LocalVariableEntry> lvttEntries = new ArrayList<>(
                                plan.lvttCount());
                        for (int i = 0; i < plan.lvttCount(); i++) {
                            int idx = plan.lvttStartIdx() + i;
                            int startP = lvttBciP[idx];
                            int startPc = unrenumberBci(startP, plan.boundaryOffsets());
                            int endPc = unrenumberBci(startP + lvttSpanO[idx],
                                    plan.boundaryOffsets());
                            lvttEntries.add(new ClassFileWriter.LocalVariableEntry(startPc,
                                    endPc - startPc, cp.utf8(lvttNameRu[idx]),
                                    cp.signature(lvttTypeRs[idx]), lvttSlot[idx]));
                        }
                        codeAttrs.add(new ClassFileWriter.AttributeData("LocalVariableTypeTable",
                                ClassFileWriter.buildLocalVariableTableAttribute(classCp,
                                        lvttEntries)));
                    }
                    appendCustomZeroLengthAttrs(plan.codeFlags(), customAttrsByCtx.get(CTX_CODE),
                            codeAttrs);

                    mAttrs.add(new ClassFileWriter.AttributeData("Code",
                            ClassFileWriter.buildCodeAttribute(classCp, plan.maxStack(),
                                    plan.maxLocals(), codeBytes, handlers, codeAttrs)));
                }

                if ((mFlag & (1L << 18)) != 0) {
                    int excN = methodExcCounts[methodExcCountCursor++];
                    List<String> excClasses = new ArrayList<>(excN);
                    for (int i = 0; i < excN; i++) {
                        excClasses.add(cp.className(methodExcClasses[methodExcClassCursor++]));
                    }
                    mAttrs.add(new ClassFileWriter.AttributeData("Exceptions",
                            ClassFileWriter.buildExceptionsAttribute(classCp, excClasses)));
                }
                if ((mFlag & (1L << 19)) != 0) {
                    String sig = cp.signature(methodSig[methodSigCursor++]);
                    mAttrs.add(new ClassFileWriter.AttributeData("Signature",
                            ClassFileWriter.buildU2Attribute(classCp.addUtf8(sig))));
                }
                if ((mFlag & (1L << 20)) != 0) {
                    mAttrs.add(new ClassFileWriter.AttributeData("Deprecated", new byte[0]));
                }
                appendCustomZeroLengthAttrs(mFlag, customAttrsByCtx.get(CTX_METHOD), mAttrs);
                methods.add(new ClassFileWriter.MethodData(mAccess, mName, mDesc, mAttrs));
            }

            List<ClassFileWriter.AttributeData> cAttrs = new ArrayList<>();
            if ((cFlags & (1L << 17)) != 0) {
                int sfIdx = classSourceFile[classSfCursor++];
                String sfName = sfIdx == 0
                        ? defaultSourceFileName(thisClassName)
                        : cp.utf8(sfIdx - 1);
                cAttrs.add(new ClassFileWriter.AttributeData("SourceFile",
                        ClassFileWriter.buildU2Attribute(classCp.addUtf8(sfName))));
            }
            if ((cFlags & (1L << 18)) != 0) {
                String encCls = cp.className(classEnclosingClass[classEncCursor]);
                int encDescr = classEnclosingMethod[classEncCursor];
                classEncCursor++;
                String encMName = encDescr == 0 ? null : cp.descrName(encDescr - 1);
                String encMDesc = encDescr == 0 ? null : cp.descrType(encDescr - 1);
                cAttrs.add(new ClassFileWriter.AttributeData("EnclosingMethod", ClassFileWriter
                        .buildEnclosingMethodAttribute(classCp, encCls, encMName, encMDesc)));
            }
            if ((cFlags & (1L << 19)) != 0) {
                String sig = cp.signature(classSig[classSigCursor++]);
                cAttrs.add(new ClassFileWriter.AttributeData("Signature",
                        ClassFileWriter.buildU2Attribute(classCp.addUtf8(sig))));
            }
            if ((cFlags & (1L << 20)) != 0) {
                cAttrs.add(new ClassFileWriter.AttributeData("Deprecated", new byte[0]));
            }
            if ((cFlags & (1L << 23)) != 0) {
                int icN = classIcCounts[classIcCountCursor++];
                List<ClassFileWriter.InnerClassEntry> entries = new ArrayList<>(icN);
                for (int i = 0; i < icN; i++) {
                    int rcIdx = classIcRc[classIcEntryCursor];
                    int icFlag = classIcFlags[classIcEntryCursor];
                    classIcEntryCursor++;
                    String innerCls = cp.className(rcIdx);
                    String outerCls;
                    String innerName;
                    if ((icFlag & 0x10000) != 0) {
                        int outIdx = classIcOuter[classIcExplicitCursor];
                        int nameIdx = classIcName[classIcExplicitCursor];
                        classIcExplicitCursor++;
                        outerCls = outIdx == 0 ? null : cp.className(outIdx - 1);
                        innerName = nameIdx == 0 ? null : cp.utf8(nameIdx - 1);
                    } else {
                        InnerClassDef global = findGlobalInnerClass(globalInnerClasses, rcIdx);
                        if (global != null) {
                            outerCls = global.outerClass();
                            innerName = global.innerName();
                        } else {
                            outerCls = inferOuterClass(innerCls);
                            innerName = inferInnerName(innerCls);
                        }
                    }
                    entries.add(new ClassFileWriter.InnerClassEntry(innerCls, outerCls, innerName,
                            icFlag & 0xFFFF));
                }
                cAttrs.add(new ClassFileWriter.AttributeData("InnerClasses",
                        ClassFileWriter.buildInnerClassesAttribute(classCp, entries)));
            }
            appendCustomZeroLengthAttrs(cFlags, customAttrsByCtx.get(CTX_CLASS), cAttrs);

            byte[] classBytes = ClassFileWriter.writeClass(classCp, minorVer, majorVer,
                    classAccessFlags, thisClassName, superClassName, interfaces, fields, methods,
                    cAttrs);
            classesOut.put(thisClassName + ".class", classBytes);
        }
    }

    private static List<AttrDef> readAttrDefinitions(BandReader reader, SegmentConstantPool cp,
            int count) throws IOException {
        if (count == 0) {
            return List.of();
        }
        int[] headers = reader.readBand(count, BhsdCodec.BYTE1, false);
        int[] names = reader.readBand(count, BhsdCodec.UNSIGNED5);
        int[] layouts = reader.readBand(count, BhsdCodec.UNSIGNED5);
        List<AttrDef> defs = new ArrayList<>(count);
        for (int i = 0; i < count; i++) {
            int hdr = headers[i];
            int ctx = hdr & 3;
            int idx = (hdr >>> 2) - 1;
            defs.add(new AttrDef(ctx, idx, cp.utf8(names[i]), cp.utf8(layouts[i])));
        }
        return List.copyOf(defs);
    }

    private static List<InnerClassDef> readInnerClassBands(BandReader reader,
            SegmentConstantPool cp, int count) throws IOException {
        if (count == 0) {
            return List.of();
        }
        int[] thisClasses = reader.readBand(count, BhsdCodec.UDELTA5);
        int[] flags = reader.readBand(count, BhsdCodec.UNSIGNED5);
        int explicitCount = 0;
        for (int flag : flags) {
            if ((flag & 0x10000) != 0) {
                explicitCount++;
            }
        }
        int[] outerClasses = reader.readBand(explicitCount, BhsdCodec.DELTA5);
        int[] names = reader.readBand(explicitCount, BhsdCodec.DELTA5);
        List<InnerClassDef> defs = new ArrayList<>(count);
        int explicitCursor = 0;
        for (int i = 0; i < count; i++) {
            int clsIdx = thisClasses[i];
            String clsName = cp.className(clsIdx);
            int flag = flags[i];
            String outer;
            String innerName;
            if ((flag & 0x10000) != 0) {
                int outIdx = outerClasses[explicitCursor];
                int nameIdx = names[explicitCursor];
                explicitCursor++;
                outer = outIdx == 0 ? null : cp.className(outIdx - 1);
                innerName = nameIdx == 0 ? null : cp.utf8(nameIdx - 1);
            } else {
                outer = inferOuterClass(clsName);
                innerName = inferInnerName(clsName);
            }
            defs.add(new InnerClassDef(clsIdx, flag & 0xFFFF, outer, innerName));
        }
        return List.copyOf(defs);
    }

    private static long[] readFlags(BandReader reader, int count, boolean haveHi)
            throws IOException {
        int[] hi = haveHi ? reader.readBand(count, BhsdCodec.UNSIGNED5) : null;
        int[] lo = reader.readBand(count, BhsdCodec.UNSIGNED5);
        long[] flags = new long[count];
        for (int i = 0; i < count; i++) {
            long hiWord = hi != null ? (((long) hi[i]) << 32) : 0L;
            flags[i] = hiWord | (lo[i] & 0xFFFFFFFFL);
        }
        return flags;
    }

    private static BytecodeBands readBytecodeBands(BandReader reader, int codeCount)
            throws IOException {
        ByteArrayOutputStream codesOut = new ByteArrayOutputStream(Math.max(64, codeCount * 32));
        int caseCountN = 0;
        int byteN = 0;
        int shortN = 0;
        int localN = 0;
        int labelN = 0;
        int intN = 0;
        int floatN = 0;
        int longN = 0;
        int doubleN = 0;
        int stringN = 0;
        int classN = 0;
        int fieldN = 0;
        int methodN = 0;
        int imethodN = 0;
        int thisFieldN = 0;
        int superFieldN = 0;
        int thisMethodN = 0;
        int superMethodN = 0;
        int initRefN = 0;
        int escRefN = 0;
        int escN = 0;

        int completed = 0;
        boolean inWide = false;
        while (completed < codeCount) {
            int op = reader.readUnsignedByte();
            codesOut.write(op);
            if (inWide) {
                inWide = false;
                localN++;
                if (op == OP_IINC) {
                    shortN++;
                }
                continue;
            }
            if (op == OP_END_MARKER) {
                completed++;
                continue;
            }
            if (op == OP_WIDE) {
                inWide = true;
                continue;
            }
            switch (op) {
                case OP_BIPUSH, OP_NEWARRAY -> byteN++;
                case OP_SIPUSH -> shortN++;
                case OP_LDC, OP_LDC_W -> stringN++;
                case OP_LDC2_W -> longN++;
                case 21, 22, 23, 24, 25, 54, 55, 56, 57, 58, OP_RET -> localN++;
                case OP_IINC -> {
                    localN++;
                    byteN++;
                }
                case 153, 154, 155, 156, 157, 158, 159, 160, 161, 162, 163, 164, 165, 166, 167, 168,
                        OP_IFNULL, OP_IFNONNULL, OP_GOTO_W, OP_JSR_W ->
                    labelN++;
                case OP_TABLESWITCH, OP_LOOKUPSWITCH -> {
                    caseCountN++;
                    labelN++;
                }
                case OP_GETSTATIC, OP_PUTSTATIC, OP_GETFIELD, OP_PUTFIELD -> fieldN++;
                case OP_INVOKEVIRTUAL, OP_INVOKESPECIAL, OP_INVOKESTATIC -> methodN++;
                case OP_INVOKEINTERFACE -> imethodN++;
                case OP_NEW, OP_ANEWARRAY, OP_CHECKCAST, OP_INSTANCEOF, 233, 236 -> classN++;
                case OP_MULTIANEWARRAY -> {
                    classN++;
                    byteN++;
                }
                case 202, 203, 204, 205, 209, 210, 211, 212 -> thisFieldN++;
                case 206, 207, 208, 213, 214, 215 -> thisMethodN++;
                case 216, 217, 218, 219, 223, 224, 225, 226 -> superFieldN++;
                case 220, 221, 222, 227, 228, 229 -> superMethodN++;
                case 230, 231, 232 -> initRefN++;
                case 234, 237 -> intN++;
                case 235, 238 -> floatN++;
                case 239 -> doubleN++;
                case OP_REF_ESCAPE -> escRefN++;
                case OP_BYTE_ESCAPE -> escN++;
                default -> {
                    if (op >= 202) {
                        throw new IOException("Unsupported Pack200 bytecode opcode: " + op);
                    }
                }
            }
        }

        byte[] codes = codesOut.toByteArray();
        int[] caseCount = reader.readBand(caseCountN, BhsdCodec.UNSIGNED5);
        int caseValueN = 0;
        int ccIdx = 0;
        boolean wideScan = false;
        for (byte rawOp : codes) {
            int op = rawOp & 0xFF;
            if (wideScan) {
                wideScan = false;
                continue;
            }
            if (op == OP_WIDE) {
                wideScan = true;
                continue;
            }
            if (op == OP_TABLESWITCH) {
                int count = caseCount[ccIdx++];
                caseValueN += 1;
                labelN += count;
            } else if (op == OP_LOOKUPSWITCH) {
                int count = caseCount[ccIdx++];
                caseValueN += count;
                labelN += count;
            }
        }

        int[] caseValue = reader.readBand(caseValueN, BhsdCodec.DELTA5);
        int[] bytes = reader.readBand(byteN, BhsdCodec.BYTE1, false);
        int[] shorts = reader.readBand(shortN, BhsdCodec.DELTA5);
        int[] locals = reader.readBand(localN, BhsdCodec.UNSIGNED5);
        int[] labels = reader.readBand(labelN, BhsdCodec.BRANCH5);
        int[] intRefs = reader.readBand(intN, BhsdCodec.DELTA5);
        int[] floatRefs = reader.readBand(floatN, BhsdCodec.DELTA5);
        int[] longRefs = reader.readBand(longN, BhsdCodec.DELTA5);
        int[] doubleRefs = reader.readBand(doubleN, BhsdCodec.DELTA5);
        int[] stringRefs = reader.readBand(stringN, BhsdCodec.DELTA5);
        int[] classRefs = reader.readBand(classN, BhsdCodec.UNSIGNED5);
        int[] fieldRefs = reader.readBand(fieldN, BhsdCodec.DELTA5);
        int[] methodRefs = reader.readBand(methodN, BhsdCodec.UNSIGNED5);
        int[] imethodRefs = reader.readBand(imethodN, BhsdCodec.DELTA5);
        int[] thisFields = reader.readBand(thisFieldN, BhsdCodec.UNSIGNED5);
        int[] superFields = reader.readBand(superFieldN, BhsdCodec.UNSIGNED5);
        int[] thisMethods = reader.readBand(thisMethodN, BhsdCodec.UNSIGNED5);
        int[] superMethods = reader.readBand(superMethodN, BhsdCodec.UNSIGNED5);
        int[] initRefs = reader.readBand(initRefN, BhsdCodec.UNSIGNED5);
        if (escRefN > 0) {
            throw new IOException("Unsupported Pack200 ref_escape instructions: " + escRefN);
        }
        int[] escSizes = reader.readBand(escN, BhsdCodec.UNSIGNED5);
        int[] escBytes = reader.readBand(sum(escSizes), BhsdCodec.BYTE1, false);

        return new BytecodeBands(codes, caseCount, caseValue, bytes, shorts, locals, labels,
                intRefs, floatRefs, longRefs, doubleRefs, stringRefs, classRefs, fieldRefs,
                methodRefs, imethodRefs, thisFields, superFields, thisMethods, superMethods,
                initRefs, escSizes, escBytes);
    }

    private static DecodedCodePlan decodeMethodBytecodePlan(BytecodeBands bc,
            SegmentConstantPool cp, ClassFileWriter.ConstantPoolBuilder classCp, int thisClassIdx,
            int superClassIdx, int maxStack, int maxLocals, int handlerStartIdx, int handlerCount,
            long codeFlags, int lntStartIdx, int lntCount, int lvtStartIdx, int lvtCount,
            int lvttStartIdx, int lvttCount) throws IOException {
        List<RawInstruction> instructions = new ArrayList<>();
        int[] boundaries = new int[64];
        int boundaryCount = 0;
        int byteOffset = 0;
        int lastNewClassIdx = -1;

        while (true) {
            int op = bc.codes[bc.codePos++] & 0xFF;
            if (op == OP_END_MARKER) {
                break;
            }
            int instrIdx = boundaryCount;
            if (boundaryCount + 2 >= boundaries.length) {
                boundaries = Arrays.copyOf(boundaries, boundaries.length * 2);
            }
            boundaries[boundaryCount++] = byteOffset;

            if (op == OP_WIDE) {
                int subOp = bc.codes[bc.codePos++] & 0xFF;
                int local = bc.locals[bc.localPos++];
                if (subOp == OP_IINC) {
                    int delta = bc.shorts[bc.shortPos++];
                    instructions.add(new RawInstruction(RawInstruction.KIND_WIDE_IINC, op, subOp,
                            byteOffset, instrIdx, local, delta, null, null));
                    byteOffset += 6;
                } else {
                    instructions.add(new RawInstruction(RawInstruction.KIND_WIDE_LOCAL, op, subOp,
                            byteOffset, instrIdx, local, 0, null, null));
                    byteOffset += 4;
                }
                continue;
            }

            if (op == OP_BIPUSH || op == OP_NEWARRAY) {
                int arg = bc.bytes[bc.bytePos++];
                instructions.add(new RawInstruction(RawInstruction.KIND_BYTE, op, 0, byteOffset,
                        instrIdx, arg, 0, null, null));
                byteOffset += 2;
            } else if (op == OP_SIPUSH) {
                int arg = bc.shorts[bc.shortPos++];
                instructions.add(new RawInstruction(RawInstruction.KIND_SHORT, op, 0, byteOffset,
                        instrIdx, arg, 0, null, null));
                byteOffset += 3;
            } else if ((op >= 21 && op <= 25) || (op >= 54 && op <= 58) || op == OP_RET) {
                int local = bc.locals[bc.localPos++];
                instructions.add(new RawInstruction(RawInstruction.KIND_LOCAL, op, 0, byteOffset,
                        instrIdx, local, 0, null, null));
                byteOffset += 2;
            } else if (op == OP_IINC) {
                int local = bc.locals[bc.localPos++];
                int delta = bc.bytes[bc.bytePos++];
                instructions.add(new RawInstruction(RawInstruction.KIND_IINC, op, 0, byteOffset,
                        instrIdx, local, delta, null, null));
                byteOffset += 3;
            } else if ((op >= 153 && op <= 168) || op == OP_IFNULL || op == OP_IFNONNULL) {
                int label = bc.labels[bc.labelPos++];
                instructions.add(new RawInstruction(RawInstruction.KIND_BRANCH2, op, 0, byteOffset,
                        instrIdx, label, 0, null, null));
                byteOffset += 3;
            } else if (op == OP_GOTO_W || op == OP_JSR_W) {
                int label = bc.labels[bc.labelPos++];
                instructions.add(new RawInstruction(RawInstruction.KIND_BRANCH4, op, 0, byteOffset,
                        instrIdx, label, 0, null, null));
                byteOffset += 5;
            } else if (op == OP_TABLESWITCH) {
                int count = bc.caseCount[bc.caseCountPos++];
                int low = bc.caseValue[bc.caseValuePos++];
                int[] labelArr = new int[count + 1];
                for (int i = 0; i <= count; i++) {
                    labelArr[i] = bc.labels[bc.labelPos++];
                }
                int pad = (4 - ((byteOffset + 1) & 3)) & 3;
                instructions.add(new RawInstruction(RawInstruction.KIND_TABLESWITCH, op, pad,
                        byteOffset, instrIdx, low, count, labelArr, null));
                byteOffset += 1 + pad + 12 + count * 4;
            } else if (op == OP_LOOKUPSWITCH) {
                int count = bc.caseCount[bc.caseCountPos++];
                int[] keysAndLabels = new int[count * 2 + 1];
                keysAndLabels[0] = bc.labels[bc.labelPos++];
                for (int i = 0; i < count; i++) {
                    keysAndLabels[1 + i] = bc.caseValue[bc.caseValuePos++];
                }
                for (int i = 0; i < count; i++) {
                    keysAndLabels[1 + count + i] = bc.labels[bc.labelPos++];
                }
                int pad = (4 - ((byteOffset + 1) & 3)) & 3;
                instructions.add(new RawInstruction(RawInstruction.KIND_LOOKUPSWITCH, op, pad,
                        byteOffset, instrIdx, count, 0, keysAndLabels, null));
                byteOffset += 1 + pad + 8 + count * 8;
            } else if (op == OP_LDC) {
                int strIdx = bc.stringRefs[bc.stringRefPos++];
                classCp.preAllocateString(cp.stringValue(strIdx));
                instructions.add(new RawInstruction(RawInstruction.KIND_LDC_STRING, OP_LDC, 0,
                        byteOffset, instrIdx, strIdx, 0, null, null));
                byteOffset += 2;
            } else if (op == OP_LDC_W) {
                int strIdx = bc.stringRefs[bc.stringRefPos++];
                instructions.add(new RawInstruction(RawInstruction.KIND_LDC_STRING, OP_LDC_W, 0,
                        byteOffset, instrIdx, strIdx, 0, null, null));
                byteOffset += 3;
            } else if (op == OP_LDC2_W) {
                int longIdx = bc.longRefs[bc.longRefPos++];
                instructions.add(new RawInstruction(RawInstruction.KIND_LDC_LONG, OP_LDC2_W, 0,
                        byteOffset, instrIdx, longIdx, 0, null, null));
                byteOffset += 3;
            } else if (op == 233) {
                int clsIdx = resolveBcClassRef(bc.classRefs[bc.classRefPos++], thisClassIdx);
                classCp.preAllocateClass(cp.className(clsIdx));
                instructions.add(new RawInstruction(RawInstruction.KIND_LDC_CLASS, OP_LDC, 0,
                        byteOffset, instrIdx, clsIdx, 0, null, null));
                byteOffset += 2;
            } else if (op == 234) {
                int intIdx = bc.intRefs[bc.intRefPos++];
                classCp.preAllocateInt(cp.intValue(intIdx));
                instructions.add(new RawInstruction(RawInstruction.KIND_LDC_INT, OP_LDC, 0,
                        byteOffset, instrIdx, intIdx, 0, null, null));
                byteOffset += 2;
            } else if (op == 235) {
                int fltIdx = bc.floatRefs[bc.floatRefPos++];
                classCp.preAllocateFloatBits(cp.floatBits(fltIdx));
                instructions.add(new RawInstruction(RawInstruction.KIND_LDC_FLOAT, OP_LDC, 0,
                        byteOffset, instrIdx, fltIdx, 0, null, null));
                byteOffset += 2;
            } else if (op == 236) {
                int clsIdx = resolveBcClassRef(bc.classRefs[bc.classRefPos++], thisClassIdx);
                instructions.add(new RawInstruction(RawInstruction.KIND_LDC_CLASS, OP_LDC_W, 0,
                        byteOffset, instrIdx, clsIdx, 0, null, null));
                byteOffset += 3;
            } else if (op == 237) {
                int intIdx = bc.intRefs[bc.intRefPos++];
                instructions.add(new RawInstruction(RawInstruction.KIND_LDC_INT, OP_LDC_W, 0,
                        byteOffset, instrIdx, intIdx, 0, null, null));
                byteOffset += 3;
            } else if (op == 238) {
                int fltIdx = bc.floatRefs[bc.floatRefPos++];
                instructions.add(new RawInstruction(RawInstruction.KIND_LDC_FLOAT, OP_LDC_W, 0,
                        byteOffset, instrIdx, fltIdx, 0, null, null));
                byteOffset += 3;
            } else if (op == 239) {
                int dblIdx = bc.doubleRefs[bc.doubleRefPos++];
                instructions.add(new RawInstruction(RawInstruction.KIND_LDC_DOUBLE, OP_LDC2_W, 0,
                        byteOffset, instrIdx, dblIdx, 0, null, null));
                byteOffset += 3;
            } else if (op >= OP_GETSTATIC && op <= OP_PUTFIELD) {
                int fieldIdx = bc.fieldRefs[bc.fieldRefPos++];
                instructions.add(new RawInstruction(RawInstruction.KIND_FIELD, op, 0, byteOffset,
                        instrIdx, fieldIdx, 0, null, null));
                byteOffset += 3;
            } else if (op >= OP_INVOKEVIRTUAL && op <= OP_INVOKESTATIC) {
                int methodIdx = bc.methodRefs[bc.methodRefPos++];
                instructions.add(new RawInstruction(RawInstruction.KIND_METHOD, op, 0, byteOffset,
                        instrIdx, methodIdx, 0, null, null));
                byteOffset += 3;
            } else if (op == OP_INVOKEINTERFACE) {
                int imethodIdx = bc.imethodRefs[bc.imethodRefPos++];
                instructions.add(new RawInstruction(RawInstruction.KIND_IMETHOD, op, 0, byteOffset,
                        instrIdx, imethodIdx, 0, null, null));
                byteOffset += 5;
            } else if (op == OP_NEW || op == OP_ANEWARRAY || op == OP_CHECKCAST
                    || op == OP_INSTANCEOF) {
                int clsIdx = resolveBcClassRef(bc.classRefs[bc.classRefPos++], thisClassIdx);
                if (op == OP_NEW) {
                    lastNewClassIdx = clsIdx;
                }
                instructions.add(new RawInstruction(RawInstruction.KIND_CLASS, op, 0, byteOffset,
                        instrIdx, clsIdx, 0, null, null));
                byteOffset += 3;
            } else if (op == OP_MULTIANEWARRAY) {
                int clsIdx = resolveBcClassRef(bc.classRefs[bc.classRefPos++], thisClassIdx);
                int dims = bc.bytes[bc.bytePos++];
                instructions.add(new RawInstruction(RawInstruction.KIND_MULTIANEWARRAY, op, 0,
                        byteOffset, instrIdx, clsIdx, dims, null, null));
                byteOffset += 4;
            } else if (op >= 202 && op <= 205) {
                int fieldIdx = cp.classFieldAt(thisClassIdx, bc.thisFields[bc.thisFieldPos++]);
                instructions.add(
                        new RawInstruction(RawInstruction.KIND_FIELD, OP_GETSTATIC + (op - 202), 0,
                                byteOffset, instrIdx, fieldIdx, 0, null, null));
                byteOffset += 3;
            } else if (op >= 206 && op <= 208) {
                int methodIdx = cp.classMethodAt(thisClassIdx, bc.thisMethods[bc.thisMethodPos++]);
                instructions.add(new RawInstruction(RawInstruction.KIND_METHOD,
                        OP_INVOKEVIRTUAL + (op - 206), 0, byteOffset, instrIdx, methodIdx, 0, null,
                        null));
                byteOffset += 3;
            } else if (op >= 209 && op <= 212) {
                int fieldIdx = cp.classFieldAt(thisClassIdx, bc.thisFields[bc.thisFieldPos++]);
                boundaries[boundaryCount++] = byteOffset + 1;
                instructions.add(new RawInstruction(RawInstruction.KIND_ALOAD0_FIELD,
                        OP_GETSTATIC + (op - 209), 0, byteOffset, instrIdx, fieldIdx, 0, null,
                        null));
                byteOffset += 4;
            } else if (op >= 213 && op <= 215) {
                int methodIdx = cp.classMethodAt(thisClassIdx, bc.thisMethods[bc.thisMethodPos++]);
                boundaries[boundaryCount++] = byteOffset + 1;
                instructions.add(new RawInstruction(RawInstruction.KIND_ALOAD0_METHOD,
                        OP_INVOKEVIRTUAL + (op - 213), 0, byteOffset, instrIdx, methodIdx, 0, null,
                        null));
                byteOffset += 4;
            } else if (op >= 216 && op <= 219) {
                int fieldIdx = cp.classFieldAt(superClassIdx, bc.superFields[bc.superFieldPos++]);
                instructions.add(
                        new RawInstruction(RawInstruction.KIND_FIELD, OP_GETSTATIC + (op - 216), 0,
                                byteOffset, instrIdx, fieldIdx, 0, null, null));
                byteOffset += 3;
            } else if (op >= 220 && op <= 222) {
                int methodIdx = cp.classMethodAt(superClassIdx,
                        bc.superMethods[bc.superMethodPos++]);
                instructions.add(new RawInstruction(RawInstruction.KIND_METHOD,
                        OP_INVOKEVIRTUAL + (op - 220), 0, byteOffset, instrIdx, methodIdx, 0, null,
                        null));
                byteOffset += 3;
            } else if (op >= 223 && op <= 226) {
                int fieldIdx = cp.classFieldAt(superClassIdx, bc.superFields[bc.superFieldPos++]);
                boundaries[boundaryCount++] = byteOffset + 1;
                instructions.add(new RawInstruction(RawInstruction.KIND_ALOAD0_FIELD,
                        OP_GETSTATIC + (op - 223), 0, byteOffset, instrIdx, fieldIdx, 0, null,
                        null));
                byteOffset += 4;
            } else if (op >= 227 && op <= 229) {
                int methodIdx = cp.classMethodAt(superClassIdx,
                        bc.superMethods[bc.superMethodPos++]);
                boundaries[boundaryCount++] = byteOffset + 1;
                instructions.add(new RawInstruction(RawInstruction.KIND_ALOAD0_METHOD,
                        OP_INVOKEVIRTUAL + (op - 227), 0, byteOffset, instrIdx, methodIdx, 0, null,
                        null));
                byteOffset += 4;
            } else if (op == 230) {
                int methodIdx = cp.classInitAt(thisClassIdx, bc.initRefs[bc.initRefPos++]);
                instructions.add(new RawInstruction(RawInstruction.KIND_METHOD, OP_INVOKESPECIAL, 0,
                        byteOffset, instrIdx, methodIdx, 0, null, null));
                byteOffset += 3;
            } else if (op == 231) {
                int methodIdx = cp.classInitAt(superClassIdx, bc.initRefs[bc.initRefPos++]);
                instructions.add(new RawInstruction(RawInstruction.KIND_METHOD, OP_INVOKESPECIAL, 0,
                        byteOffset, instrIdx, methodIdx, 0, null, null));
                byteOffset += 3;
            } else if (op == 232) {
                if (lastNewClassIdx < 0) {
                    throw new IOException("invokespecial_new_init without preceding new opcode.");
                }
                int methodIdx = cp.classInitAt(lastNewClassIdx, bc.initRefs[bc.initRefPos++]);
                instructions.add(new RawInstruction(RawInstruction.KIND_METHOD, OP_INVOKESPECIAL, 0,
                        byteOffset, instrIdx, methodIdx, 0, null, null));
                byteOffset += 3;
            } else if (op == OP_BYTE_ESCAPE) {
                int len = bc.escSizes[bc.escSizePos++];
                byte[] raw = new byte[len];
                for (int i = 0; i < len; i++) {
                    raw[i] = (byte) bc.escBytes[bc.escBytePos++];
                }
                instructions.add(new RawInstruction(RawInstruction.KIND_RAW_BYTES, op, 0,
                        byteOffset, instrIdx, 0, 0, null, raw));
                byteOffset += len;
            } else {
                instructions.add(new RawInstruction(RawInstruction.KIND_SIMPLE, op, 0, byteOffset,
                        instrIdx, 0, 0, null, null));
                byteOffset += 1;
            }
        }

        if (boundaryCount >= boundaries.length) {
            boundaries = Arrays.copyOf(boundaries, boundaries.length + 1);
        }
        boundaries[boundaryCount] = byteOffset;
        int[] trimmedBoundaries = Arrays.copyOf(boundaries, boundaryCount + 1);

        return new DecodedCodePlan(maxStack, maxLocals, instructions, trimmedBoundaries, byteOffset,
                handlerStartIdx, handlerCount, codeFlags, lntStartIdx, lntCount, lvtStartIdx,
                lvtCount, lvttStartIdx, lvttCount);
    }

    private static byte[] emitMethodBytecode(DecodedCodePlan plan, SegmentConstantPool cp,
            ClassFileWriter.ConstantPoolBuilder classCp) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream(plan.codeLength());
        int[] boundaries = plan.boundaryOffsets();

        for (RawInstruction ins : plan.instructions()) {
            switch (ins.kind()) {
                case RawInstruction.KIND_SIMPLE -> out.write(ins.opcode());
                case RawInstruction.KIND_BYTE, RawInstruction.KIND_LOCAL -> {
                    out.write(ins.opcode());
                    out.write(ins.intArg1() & 0xFF);
                }
                case RawInstruction.KIND_SHORT -> {
                    out.write(ins.opcode());
                    ClassFileWriter.writeU2(out, ins.intArg1());
                }
                case RawInstruction.KIND_IINC -> {
                    out.write(ins.opcode());
                    out.write(ins.intArg1() & 0xFF);
                    out.write(ins.intArg2() & 0xFF);
                }
                case RawInstruction.KIND_WIDE_LOCAL -> {
                    out.write(OP_WIDE);
                    out.write(ins.subOpcode());
                    ClassFileWriter.writeU2(out, ins.intArg1());
                }
                case RawInstruction.KIND_WIDE_IINC -> {
                    out.write(OP_WIDE);
                    out.write(OP_IINC);
                    ClassFileWriter.writeU2(out, ins.intArg1());
                    ClassFileWriter.writeU2(out, ins.intArg2());
                }
                case RawInstruction.KIND_BRANCH2 -> {
                    int targetPc = unrenumberBci(ins.instrIndex() + ins.intArg1(), boundaries);
                    int offset = targetPc - ins.byteOffset();
                    out.write(ins.opcode());
                    ClassFileWriter.writeU2(out, offset);
                }
                case RawInstruction.KIND_BRANCH4 -> {
                    int targetPc = unrenumberBci(ins.instrIndex() + ins.intArg1(), boundaries);
                    int offset = targetPc - ins.byteOffset();
                    out.write(ins.opcode());
                    ClassFileWriter.writeU4(out, offset);
                }
                case RawInstruction.KIND_TABLESWITCH -> {
                    out.write(OP_TABLESWITCH);
                    for (int i = 0; i < ins.subOpcode(); i++) {
                        out.write(0);
                    }
                    int[] labels = ins.extraInts();
                    int low = ins.intArg1();
                    int count = ins.intArg2();
                    int defPc = unrenumberBci(ins.instrIndex() + labels[0], boundaries);
                    ClassFileWriter.writeU4(out, defPc - ins.byteOffset());
                    ClassFileWriter.writeU4(out, low);
                    ClassFileWriter.writeU4(out, low + count - 1);
                    for (int i = 0; i < count; i++) {
                        int casePc = unrenumberBci(ins.instrIndex() + labels[1 + i], boundaries);
                        ClassFileWriter.writeU4(out, casePc - ins.byteOffset());
                    }
                }
                case RawInstruction.KIND_LOOKUPSWITCH -> {
                    out.write(OP_LOOKUPSWITCH);
                    for (int i = 0; i < ins.subOpcode(); i++) {
                        out.write(0);
                    }
                    int count = ins.intArg1();
                    int[] keysAndLabels = ins.extraInts();
                    int defPc = unrenumberBci(ins.instrIndex() + keysAndLabels[0], boundaries);
                    ClassFileWriter.writeU4(out, defPc - ins.byteOffset());
                    ClassFileWriter.writeU4(out, count);
                    for (int i = 0; i < count; i++) {
                        ClassFileWriter.writeU4(out, keysAndLabels[1 + i]);
                        int casePc = unrenumberBci(ins.instrIndex() + keysAndLabels[1 + count + i],
                                boundaries);
                        ClassFileWriter.writeU4(out, casePc - ins.byteOffset());
                    }
                }
                case RawInstruction.KIND_LDC_STRING -> {
                    int idx = classCp.addString(cp.stringValue(ins.intArg1()));
                    emitLdc(out, ins.opcode(), idx);
                }
                case RawInstruction.KIND_LDC_INT -> {
                    int idx = classCp.addInt(cp.intValue(ins.intArg1()));
                    emitLdc(out, ins.opcode(), idx);
                }
                case RawInstruction.KIND_LDC_FLOAT -> {
                    int idx = classCp.addFloatBits(cp.floatBits(ins.intArg1()));
                    emitLdc(out, ins.opcode(), idx);
                }
                case RawInstruction.KIND_LDC_CLASS -> {
                    int idx = classCp.addClass(cp.className(ins.intArg1()));
                    emitLdc(out, ins.opcode(), idx);
                }
                case RawInstruction.KIND_LDC_LONG -> {
                    int idx = classCp.addLong(cp.longValue(ins.intArg1()));
                    out.write(OP_LDC2_W);
                    ClassFileWriter.writeU2(out, idx);
                }
                case RawInstruction.KIND_LDC_DOUBLE -> {
                    int idx = classCp.addDoubleBits(cp.doubleBits(ins.intArg1()));
                    out.write(OP_LDC2_W);
                    ClassFileWriter.writeU2(out, idx);
                }
                case RawInstruction.KIND_FIELD -> {
                    int idx = internFieldRef(cp, classCp, ins.intArg1());
                    out.write(ins.opcode());
                    ClassFileWriter.writeU2(out, idx);
                }
                case RawInstruction.KIND_METHOD -> {
                    int idx = internMethodRef(cp, classCp, ins.intArg1());
                    out.write(ins.opcode());
                    ClassFileWriter.writeU2(out, idx);
                }
                case RawInstruction.KIND_IMETHOD -> {
                    int imIdx = ins.intArg1();
                    String owner = cp.className(cp.imethodClass(imIdx));
                    int descrIdx = cp.imethodDescr(imIdx);
                    String name = cp.descrName(descrIdx);
                    String desc = cp.descrType(descrIdx);
                    int idx = classCp.addInterfaceMethodRef(owner, name, desc);
                    out.write(OP_INVOKEINTERFACE);
                    ClassFileWriter.writeU2(out, idx);
                    out.write(countArgumentSlots(desc, false) & 0xFF);
                    out.write(0);
                }
                case RawInstruction.KIND_CLASS -> {
                    int idx = classCp.addClass(cp.className(ins.intArg1()));
                    out.write(ins.opcode());
                    ClassFileWriter.writeU2(out, idx);
                }
                case RawInstruction.KIND_MULTIANEWARRAY -> {
                    int idx = classCp.addClass(cp.className(ins.intArg1()));
                    out.write(OP_MULTIANEWARRAY);
                    ClassFileWriter.writeU2(out, idx);
                    out.write(ins.intArg2() & 0xFF);
                }
                case RawInstruction.KIND_ALOAD0_FIELD -> {
                    int idx = internFieldRef(cp, classCp, ins.intArg1());
                    out.write(OP_ALOAD_0);
                    out.write(ins.opcode());
                    ClassFileWriter.writeU2(out, idx);
                }
                case RawInstruction.KIND_ALOAD0_METHOD -> {
                    int idx = internMethodRef(cp, classCp, ins.intArg1());
                    out.write(OP_ALOAD_0);
                    out.write(ins.opcode());
                    ClassFileWriter.writeU2(out, idx);
                }
                case RawInstruction.KIND_RAW_BYTES -> out.write(ins.rawBytes());
                default -> throw new IOException("Unknown instruction kind: " + ins.kind());
            }
        }

        byte[] emitted = out.toByteArray();
        if (emitted.length != plan.codeLength()) {
            throw new IOException("Emitted bytecode length " + emitted.length
                    + " differed from planned length " + plan.codeLength());
        }
        return emitted;
    }

    private static void emitLdc(ByteArrayOutputStream out, int opcode, int cpIdx)
            throws IOException {
        if (opcode == OP_LDC) {
            if (cpIdx > 255) {
                throw new IOException("Narrow ldc constant pool index exceeded 255: " + cpIdx);
            }
            out.write(OP_LDC);
            out.write(cpIdx);
        } else {
            out.write(OP_LDC_W);
            ClassFileWriter.writeU2(out, cpIdx);
        }
    }

    private static int internFieldRef(SegmentConstantPool cp,
            ClassFileWriter.ConstantPoolBuilder classCp, int fieldIdx) throws IOException {
        String owner = cp.className(cp.fieldClass(fieldIdx));
        int descrIdx = cp.fieldDescr(fieldIdx);
        return classCp.addFieldRef(owner, cp.descrName(descrIdx), cp.descrType(descrIdx));
    }

    private static int internMethodRef(SegmentConstantPool cp,
            ClassFileWriter.ConstantPoolBuilder classCp, int methodIdx) throws IOException {
        String owner = cp.className(cp.methodClass(methodIdx));
        int descrIdx = cp.methodDescr(methodIdx);
        return classCp.addMethodRef(owner, cp.descrName(descrIdx), cp.descrType(descrIdx));
    }

    private static int internFieldConstantValue(SegmentConstantPool cp,
            ClassFileWriter.ConstantPoolBuilder classCp, String fieldDesc, int valIdx)
            throws IOException {
        if (fieldDesc.isEmpty()) {
            throw new IOException("Empty field descriptor for ConstantValue.");
        }
        return switch (fieldDesc.charAt(0)) {
            case 'B', 'C', 'I', 'S', 'Z' -> classCp.addInt(cp.intValue(valIdx));
            case 'F' -> classCp.addFloatBits(cp.floatBits(valIdx));
            case 'J' -> classCp.addLong(cp.longValue(valIdx));
            case 'D' -> classCp.addDoubleBits(cp.doubleBits(valIdx));
            case 'L' -> classCp.addString(cp.stringValue(valIdx));
            default ->
                throw new IOException("Unsupported ConstantValue field descriptor: " + fieldDesc);
        };
    }

    private static void appendCustomZeroLengthAttrs(long flags, List<AttrDef> defs,
            List<ClassFileWriter.AttributeData> out) {
        for (AttrDef def : defs) {
            int bit = def.index();
            if (bit >= 0 && bit < 63 && (flags & (1L << bit)) != 0) {
                out.add(new ClassFileWriter.AttributeData(def.name(), new byte[0]));
            }
        }
    }

    private static void readAndSkipFileBands(BandReader reader, int fileCount,
            boolean haveFileSizeHi, boolean haveFileModtime, boolean haveFileOptions)
            throws IOException {
        if (fileCount == 0) {
            return;
        }
        reader.readBand(fileCount, BhsdCodec.UNSIGNED5);
        int[] sizeHi = haveFileSizeHi ? reader.readBand(fileCount, BhsdCodec.UNSIGNED5) : null;
        int[] sizeLo = reader.readBand(fileCount, BhsdCodec.UNSIGNED5);
        if (haveFileModtime) {
            reader.readBand(fileCount, BhsdCodec.DELTA5);
        }
        int[] fileOptions = haveFileOptions
                ? reader.readBand(fileCount, BhsdCodec.UNSIGNED5)
                : null;
        long totalFileBytes = 0L;
        for (int i = 0; i < fileCount; i++) {
            boolean isClassStub = fileOptions != null && (fileOptions[i] & 2) != 0;
            if (!isClassStub) {
                long hi = sizeHi != null ? (((long) sizeHi[i]) << 32) : 0L;
                totalFileBytes += hi | (sizeLo[i] & 0xFFFFFFFFL);
            }
        }
        reader.skipRawBytes(totalFileBytes);
    }

    private static int resolveBcClassRef(int rawRef, int thisClassIdx) {
        return rawRef == 0 ? thisClassIdx : rawRef - 1;
    }

    private static int unrenumberBci(int renumbered, int[] boundaries) {
        int lastBoundaryIdx = boundaries.length - 1;
        if (renumbered >= 0 && renumbered <= lastBoundaryIdx) {
            return boundaries[renumbered];
        }
        if (renumbered < 0) {
            return renumbered;
        }
        int codeLen = boundaries[lastBoundaryIdx];
        int remaining = renumbered - lastBoundaryIdx;
        int boundaryPos = 0;
        for (int pc = 0; pc < codeLen; pc++) {
            while (boundaryPos <= lastBoundaryIdx && boundaries[boundaryPos] < pc) {
                boundaryPos++;
            }
            if (boundaryPos <= lastBoundaryIdx && boundaries[boundaryPos] == pc) {
                continue;
            }
            remaining--;
            if (remaining == 0) {
                return pc;
            }
        }
        return codeLen + remaining;
    }

    private static int countArgumentSlots(String methodDescriptor, boolean isStatic)
            throws IOException {
        int slots = isStatic ? 0 : 1;
        int idx = 1;
        int len = methodDescriptor.length();
        if (len < 2 || methodDescriptor.charAt(0) != '(') {
            throw new IOException("Invalid method descriptor: " + methodDescriptor);
        }
        while (idx < len && methodDescriptor.charAt(idx) != ')') {
            char c = methodDescriptor.charAt(idx++);
            switch (c) {
                case 'J', 'D' -> slots += 2;
                case 'L' -> {
                    int semi = methodDescriptor.indexOf(';', idx);
                    if (semi < 0) {
                        throw new IOException(
                                "Unterminated class type in descriptor: " + methodDescriptor);
                    }
                    idx = semi + 1;
                    slots++;
                }
                case '[' -> {
                    while (idx < len && methodDescriptor.charAt(idx) == '[') {
                        idx++;
                    }
                    if (idx >= len) {
                        throw new IOException(
                                "Truncated array type in descriptor: " + methodDescriptor);
                    }
                    if (methodDescriptor.charAt(idx) == 'L') {
                        int semi = methodDescriptor.indexOf(';', idx + 1);
                        if (semi < 0) {
                            throw new IOException("Unterminated array element type in descriptor: "
                                    + methodDescriptor);
                        }
                        idx = semi + 1;
                    } else {
                        idx++;
                    }
                    slots++;
                }
                default -> slots++;
            }
        }
        return slots;
    }

    private static String defaultSourceFileName(String internalClassName) {
        int slash = internalClassName.lastIndexOf('/');
        String simple = slash >= 0 ? internalClassName.substring(slash + 1) : internalClassName;
        int dollar = simple.indexOf('$');
        if (dollar >= 0) {
            simple = simple.substring(0, dollar);
        }
        return simple + ".java";
    }

    private static InnerClassDef findGlobalInnerClass(List<InnerClassDef> defs, int classIdx) {
        for (InnerClassDef def : defs) {
            if (def.thisClassIdx() == classIdx) {
                return def;
            }
        }
        return null;
    }

    private static String inferOuterClass(String innerClassName) {
        int dollar = innerClassName.lastIndexOf('$');
        if (dollar <= 0) {
            return null;
        }
        return innerClassName.substring(0, dollar);
    }

    private static String inferInnerName(String innerClassName) {
        int dollar = innerClassName.lastIndexOf('$');
        if (dollar < 0 || dollar + 1 >= innerClassName.length()) {
            return null;
        }
        String suffix = innerClassName.substring(dollar + 1);
        if (Character.isDigit(suffix.charAt(0))) {
            return null;
        }
        return suffix;
    }

    private static int sum(int[] values) {
        int total = 0;
        for (int v : values) {
            total += v;
        }
        return total;
    }

    private static int countBit(long[] flags, int bit) {
        long mask = 1L << bit;
        int count = 0;
        for (long flag : flags) {
            if ((flag & mask) != 0) {
                count++;
            }
        }
        return count;
    }

    private static void checkNoOverflowAttributes(long[] flags, String kind) throws IOException {
        if (countBit(flags, 16) > 0) {
            throw new IOException("Unsupported Pack200 overflow attribute table on " + kind + ".");
        }
    }

    private static void checkUnsupportedBits(long[] flags, long mask, String label)
            throws IOException {
        for (long flag : flags) {
            if ((flag & mask) != 0) {
                throw new IOException("Unsupported Pack200 attribute flags for " + label + ".");
            }
        }
    }
}
