package org.open592.runtime.pack200;

import java.io.IOException;

final class SegmentConstantPool {

    private final String[] utf8;
    private final int[] ints;
    private final int[] floatBits;
    private final long[] longs;
    private final long[] doubleBits;
    private final int[] stringUtf8;
    private final int[] classUtf8;
    private final String[] signatures;
    private final int[] descrNameUtf8;
    private final int[] descrTypeSig;
    private final int[] fieldClass;
    private final int[] fieldDescr;
    private final int[] methodClass;
    private final int[] methodDescr;
    private final int[] imethodClass;
    private final int[] imethodDescr;

    private final int[][] classFields;
    private final int[][] classMethods;
    private final int[][] classInits;

    private SegmentConstantPool(String[] utf8, int[] ints, int[] floatBits, long[] longs,
            long[] doubleBits, int[] stringUtf8, int[] classUtf8, String[] signatures,
            int[] descrNameUtf8, int[] descrTypeSig, int[] fieldClass, int[] fieldDescr,
            int[] methodClass, int[] methodDescr, int[] imethodClass, int[] imethodDescr)
            throws IOException {
        this.utf8 = utf8;
        this.ints = ints;
        this.floatBits = floatBits;
        this.longs = longs;
        this.doubleBits = doubleBits;
        this.stringUtf8 = stringUtf8;
        this.classUtf8 = classUtf8;
        this.signatures = signatures;
        this.descrNameUtf8 = descrNameUtf8;
        this.descrTypeSig = descrTypeSig;
        this.fieldClass = fieldClass;
        this.fieldDescr = fieldDescr;
        this.methodClass = methodClass;
        this.methodDescr = methodDescr;
        this.imethodClass = imethodClass;
        this.imethodDescr = imethodDescr;

        int classCount = classUtf8.length;
        this.classFields = buildMemberIndex(classCount, fieldClass, null);
        this.classMethods = buildMemberIndex(classCount, methodClass, null);
        boolean[] isInit = new boolean[methodClass.length];
        for (int i = 0; i < methodClass.length; i++) {
            String name = descrName(methodDescr[i]);
            isInit[i] = "<init>".equals(name);
        }
        this.classInits = buildMemberIndex(classCount, methodClass, isInit);
    }

    static SegmentConstantPool decode(BandReader reader, int utf8Count, int intCount,
            int floatCount, int longCount, int doubleCount, int stringCount, int classCount,
            int signatureCount, int descrCount, int fieldCount, int methodCount, int imethodCount)
            throws IOException {
        String[] utf8 = decodeUtf8(reader, utf8Count);
        int[] ints = reader.readBand(intCount, BhsdCodec.UDELTA5);
        int[] floatBits = reader.readBand(floatCount, BhsdCodec.UDELTA5);
        long[] longs = decodeLongPair(reader, longCount);
        long[] doubleBits = decodeLongPair(reader, doubleCount);
        int[] stringUtf8 = reader.readBand(stringCount, BhsdCodec.UDELTA5);
        int[] classUtf8 = reader.readBand(classCount, BhsdCodec.UDELTA5);
        String[] signatures = decodeSignatures(reader, signatureCount, utf8, classUtf8);
        int[] descrNameUtf8 = reader.readBand(descrCount, BhsdCodec.DELTA5);
        int[] descrTypeSig = reader.readBand(descrCount, BhsdCodec.UDELTA5);
        int[] fieldClass = reader.readBand(fieldCount, BhsdCodec.DELTA5);
        int[] fieldDescr = reader.readBand(fieldCount, BhsdCodec.UDELTA5);
        int[] methodClass = reader.readBand(methodCount, BhsdCodec.DELTA5);
        int[] methodDescr = reader.readBand(methodCount, BhsdCodec.UDELTA5);
        int[] imethodClass = reader.readBand(imethodCount, BhsdCodec.DELTA5);
        int[] imethodDescr = reader.readBand(imethodCount, BhsdCodec.UDELTA5);

        return new SegmentConstantPool(utf8, ints, floatBits, longs, doubleBits, stringUtf8,
                classUtf8, signatures, descrNameUtf8, descrTypeSig, fieldClass, fieldDescr,
                methodClass, methodDescr, imethodClass, imethodDescr);
    }

    String utf8(int index) throws IOException {
        checkIndex(index, utf8.length, "cp_Utf8");
        return utf8[index];
    }

    int intValue(int index) throws IOException {
        checkIndex(index, ints.length, "cp_Int");
        return ints[index];
    }

    int floatBits(int index) throws IOException {
        checkIndex(index, floatBits.length, "cp_Float");
        return floatBits[index];
    }

    long longValue(int index) throws IOException {
        checkIndex(index, longs.length, "cp_Long");
        return longs[index];
    }

    long doubleBits(int index) throws IOException {
        checkIndex(index, doubleBits.length, "cp_Double");
        return doubleBits[index];
    }

    String stringValue(int index) throws IOException {
        checkIndex(index, stringUtf8.length, "cp_String");
        return utf8(stringUtf8[index]);
    }

    String className(int index) throws IOException {
        checkIndex(index, classUtf8.length, "cp_Class");
        return utf8(classUtf8[index]);
    }

    String signature(int index) throws IOException {
        checkIndex(index, signatures.length, "cp_Signature");
        return signatures[index];
    }

    String descrName(int index) throws IOException {
        checkIndex(index, descrNameUtf8.length, "cp_Descr");
        return utf8(descrNameUtf8[index]);
    }

    String descrType(int index) throws IOException {
        checkIndex(index, descrTypeSig.length, "cp_Descr");
        return signature(descrTypeSig[index]);
    }

    int fieldClass(int index) throws IOException {
        checkIndex(index, fieldClass.length, "cp_Field");
        return fieldClass[index];
    }

    int fieldDescr(int index) throws IOException {
        checkIndex(index, fieldDescr.length, "cp_Field");
        return fieldDescr[index];
    }

    int methodClass(int index) throws IOException {
        checkIndex(index, methodClass.length, "cp_Method");
        return methodClass[index];
    }

    int methodDescr(int index) throws IOException {
        checkIndex(index, methodDescr.length, "cp_Method");
        return methodDescr[index];
    }

    int imethodClass(int index) throws IOException {
        checkIndex(index, imethodClass.length, "cp_Imethod");
        return imethodClass[index];
    }

    int imethodDescr(int index) throws IOException {
        checkIndex(index, imethodDescr.length, "cp_Imethod");
        return imethodDescr[index];
    }

    int classFieldAt(int classIdx, int localFieldIdx) throws IOException {
        checkIndex(classIdx, classFields.length, "classFields");
        int[] members = classFields[classIdx];
        checkIndex(localFieldIdx, members.length, "bc_thisfield/bc_superfield");
        return members[localFieldIdx];
    }

    int classMethodAt(int classIdx, int localMethodIdx) throws IOException {
        checkIndex(classIdx, classMethods.length, "classMethods");
        int[] members = classMethods[classIdx];
        checkIndex(localMethodIdx, members.length, "bc_thismethod/bc_supermethod");
        return members[localMethodIdx];
    }

    int classInitAt(int classIdx, int localInitIdx) throws IOException {
        checkIndex(classIdx, classInits.length, "classInits");
        int[] members = classInits[classIdx];
        checkIndex(localInitIdx, members.length, "bc_initref");
        return members[localInitIdx];
    }

    private static String[] decodeUtf8(BandReader reader, int count) throws IOException {
        String[] result = new String[count];
        if (count == 0) {
            return result;
        }
        result[0] = "";
        if (count == 1) {
            return result;
        }
        int[] prefixes = count > 2 ? reader.readBand(count - 2, BhsdCodec.DELTA5) : new int[0];
        int[] suffixes = reader.readBand(count - 1, BhsdCodec.UNSIGNED5);
        int totalChars = 0;
        int bigCount = 0;
        for (int suffix : suffixes) {
            if (suffix < 0) {
                throw new IOException("Negative cp_Utf8_suffix length: " + suffix);
            }
            if (suffix == 0) {
                bigCount++;
            } else {
                totalChars += suffix;
            }
        }
        int[] chars = reader.readBand(totalChars, BhsdCodec.CHAR3);
        int[] bigSuffixes = reader.readBand(bigCount, BhsdCodec.DELTA5);
        int[][] bigChars = new int[bigCount][];
        for (int i = 0; i < bigCount; i++) {
            bigChars[i] = reader.readBand(bigSuffixes[i], BhsdCodec.DELTA5);
        }

        int charPos = 0;
        int bigPos = 0;
        for (int i = 1; i < count; i++) {
            int prefixLen = i == 1 ? 0 : prefixes[i - 2];
            String prev = result[i - 1];
            if (prefixLen < 0 || prefixLen > prev.length()) {
                throw new IOException("Invalid cp_Utf8 prefix length " + prefixLen
                        + " for previous string length " + prev.length());
            }
            int suffixLen = suffixes[i - 1];
            if (suffixLen == 0) {
                int[] big = bigChars[bigPos++];
                char[] buf = new char[prefixLen + big.length];
                prev.getChars(0, prefixLen, buf, 0);
                for (int j = 0; j < big.length; j++) {
                    buf[prefixLen + j] = (char) (big[j] & 0xFFFF);
                }
                result[i] = new String(buf);
            } else {
                char[] buf = new char[prefixLen + suffixLen];
                prev.getChars(0, prefixLen, buf, 0);
                for (int j = 0; j < suffixLen; j++) {
                    buf[prefixLen + j] = (char) (chars[charPos++] & 0xFFFF);
                }
                result[i] = new String(buf);
            }
        }
        return result;
    }

    private static long[] decodeLongPair(BandReader reader, int count) throws IOException {
        int[] hi = reader.readBand(count, BhsdCodec.UDELTA5);
        int[] lo = reader.readBand(count, BhsdCodec.DELTA5);
        long[] values = new long[count];
        for (int i = 0; i < count; i++) {
            values[i] = (((long) hi[i]) << 32) | (lo[i] & 0xFFFFFFFFL);
        }
        return values;
    }

    private static String[] decodeSignatures(BandReader reader, int count, String[] utf8,
            int[] classUtf8) throws IOException {
        int[] formIndices = reader.readBand(count, BhsdCodec.DELTA5);
        int classRefCount = 0;
        for (int formIdx : formIndices) {
            checkIndex(formIdx, utf8.length, "cp_Signature_form");
            String form = utf8[formIdx];
            for (int j = 0; j < form.length(); j++) {
                if (form.charAt(j) == 'L') {
                    classRefCount++;
                }
            }
        }
        int[] sigClasses = reader.readBand(classRefCount, BhsdCodec.UDELTA5);
        String[] result = new String[count];
        int classPos = 0;
        for (int i = 0; i < count; i++) {
            String form = utf8[formIndices[i]];
            if (form.indexOf('L') < 0) {
                result[i] = form;
                continue;
            }
            StringBuilder sb = new StringBuilder(form.length() + 16);
            for (int j = 0; j < form.length(); j++) {
                char c = form.charAt(j);
                sb.append(c);
                if (c == 'L') {
                    int clsIdx = sigClasses[classPos++];
                    checkIndex(clsIdx, classUtf8.length, "cp_Signature_classes");
                    int nameIdx = classUtf8[clsIdx];
                    checkIndex(nameIdx, utf8.length, "cp_Class_utf8");
                    sb.append(utf8[nameIdx]);
                }
            }
            result[i] = sb.toString();
        }
        return result;
    }

    private static int[][] buildMemberIndex(int classCount, int[] ownerClasses, boolean[] filter)
            throws IOException {
        int[] counts = new int[classCount];
        for (int i = 0; i < ownerClasses.length; i++) {
            if (filter != null && !filter[i]) {
                continue;
            }
            int cls = ownerClasses[i];
            checkIndex(cls, classCount, "member owner class");
            counts[cls]++;
        }
        int[][] table = new int[classCount][];
        for (int c = 0; c < classCount; c++) {
            table[c] = new int[counts[c]];
        }
        int[] cursors = new int[classCount];
        for (int i = 0; i < ownerClasses.length; i++) {
            if (filter != null && !filter[i]) {
                continue;
            }
            int cls = ownerClasses[i];
            table[cls][cursors[cls]++] = i;
        }
        return table;
    }

    private static void checkIndex(int index, int length, String poolName) throws IOException {
        if (index < 0 || index >= length) {
            throw new IOException(
                    poolName + " index out of bounds: " + index + " (length " + length + ").");
        }
    }
}
