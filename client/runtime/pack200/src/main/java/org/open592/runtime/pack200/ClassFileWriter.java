package org.open592.runtime.pack200;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

final class ClassFileWriter {

    private static final int CLASSFILE_MAGIC = 0xCAFEBABE;

    private static final int TAG_UTF8 = 1;
    private static final int TAG_INTEGER = 3;
    private static final int TAG_FLOAT = 4;
    private static final int TAG_LONG = 5;
    private static final int TAG_DOUBLE = 6;
    private static final int TAG_CLASS = 7;
    private static final int TAG_STRING = 8;
    private static final int TAG_FIELDREF = 9;
    private static final int TAG_METHODREF = 10;
    private static final int TAG_INTERFACE_METHODREF = 11;
    private static final int TAG_NAME_AND_TYPE = 12;

    static final class AttributeData {

        private final String name;
        private final byte[] payload;

        AttributeData(String name, byte[] payload) {
            this.name = name;
            this.payload = payload;
        }

        String name() {
            return name;
        }

        byte[] payload() {
            return payload;
        }
    }

    record FieldData(int accessFlags, String name, String descriptor,
            List<AttributeData> attributes) {
    }

    record MethodData(int accessFlags, String name, String descriptor,
            List<AttributeData> attributes) {
    }

    record ExceptionHandler(int startPc, int endPc, int handlerPc, String catchType) {
    }

    record LineNumberEntry(int startPc, int lineNumber) {
    }

    record LocalVariableEntry(int startPc, int length, String name, String descriptor, int index) {
    }

    record InnerClassEntry(String innerClass, String outerClass, String innerName, int flags) {
    }

    static final class ConstantPoolBuilder {

        private final List<CpEntry> entries = new ArrayList<>();
        private final Map<String, Integer> utf8Map = new HashMap<>();
        private final Map<Integer, Integer> intMap = new HashMap<>();
        private final Map<Integer, Integer> floatMap = new HashMap<>();
        private final Map<Long, Integer> longMap = new HashMap<>();
        private final Map<Long, Integer> doubleMap = new HashMap<>();
        private final Map<String, Integer> classMap = new HashMap<>();
        private final Map<String, Integer> stringMap = new HashMap<>();
        private final Map<Long, Integer> nameAndTypeMap = new HashMap<>();
        private final Map<Long, Integer> fieldRefMap = new HashMap<>();
        private final Map<Long, Integer> methodRefMap = new HashMap<>();
        private final Map<Long, Integer> interfaceMethodRefMap = new HashMap<>();
        private final List<DeferredEntry> deferred = new ArrayList<>();
        private int nextIndex = 1;

        int preAllocateInt(int value) {
            return addInt(value);
        }

        int preAllocateFloatBits(int bits) {
            return addFloatBits(bits);
        }

        int preAllocateString(String value) {
            Integer existing = stringMap.get(value);
            if (existing != null) {
                return existing;
            }
            int idx = nextIndex++;
            stringMap.put(value, idx);
            CpEntry entry = new CpEntry(TAG_STRING, value, 0, 0L);
            entries.add(entry);
            deferred.add(new DeferredEntry(entry, value));
            return idx;
        }

        int preAllocateClass(String internalName) {
            Integer existing = classMap.get(internalName);
            if (existing != null) {
                return existing;
            }
            int idx = nextIndex++;
            classMap.put(internalName, idx);
            CpEntry entry = new CpEntry(TAG_CLASS, internalName, 0, 0L);
            entries.add(entry);
            deferred.add(new DeferredEntry(entry, internalName));
            return idx;
        }

        void finishPreAllocations() {
            for (DeferredEntry item : deferred) {
                item.entry.intVal = addUtf8(item.utf8Value);
            }
            deferred.clear();
        }

        int addUtf8(String value) {
            Integer existing = utf8Map.get(value);
            if (existing != null) {
                return existing;
            }
            int idx = nextIndex++;
            utf8Map.put(value, idx);
            entries.add(new CpEntry(TAG_UTF8, value, 0, 0L));
            return idx;
        }

        int addInt(int value) {
            Integer existing = intMap.get(value);
            if (existing != null) {
                return existing;
            }
            int idx = nextIndex++;
            intMap.put(value, idx);
            entries.add(new CpEntry(TAG_INTEGER, null, value, 0L));
            return idx;
        }

        int addFloatBits(int bits) {
            Integer existing = floatMap.get(bits);
            if (existing != null) {
                return existing;
            }
            int idx = nextIndex++;
            floatMap.put(bits, idx);
            entries.add(new CpEntry(TAG_FLOAT, null, bits, 0L));
            return idx;
        }

        int addLong(long value) {
            Integer existing = longMap.get(value);
            if (existing != null) {
                return existing;
            }
            int idx = nextIndex;
            nextIndex += 2;
            longMap.put(value, idx);
            entries.add(new CpEntry(TAG_LONG, null, 0, value));
            return idx;
        }

        int addDoubleBits(long bits) {
            Integer existing = doubleMap.get(bits);
            if (existing != null) {
                return existing;
            }
            int idx = nextIndex;
            nextIndex += 2;
            doubleMap.put(bits, idx);
            entries.add(new CpEntry(TAG_DOUBLE, null, 0, bits));
            return idx;
        }

        int addClass(String internalName) {
            Integer existing = classMap.get(internalName);
            if (existing != null) {
                return existing;
            }
            int nameIdx = addUtf8(internalName);
            int idx = nextIndex++;
            classMap.put(internalName, idx);
            entries.add(new CpEntry(TAG_CLASS, null, nameIdx, 0L));
            return idx;
        }

        int addString(String value) {
            Integer existing = stringMap.get(value);
            if (existing != null) {
                return existing;
            }
            int utf8Idx = addUtf8(value);
            int idx = nextIndex++;
            stringMap.put(value, idx);
            entries.add(new CpEntry(TAG_STRING, null, utf8Idx, 0L));
            return idx;
        }

        int addNameAndType(String name, String descriptor) {
            int nameIdx = addUtf8(name);
            int descIdx = addUtf8(descriptor);
            long key = (((long) nameIdx) << 32) | (descIdx & 0xFFFFFFFFL);
            Integer existing = nameAndTypeMap.get(key);
            if (existing != null) {
                return existing;
            }
            int idx = nextIndex++;
            nameAndTypeMap.put(key, idx);
            entries.add(new CpEntry(TAG_NAME_AND_TYPE, null, nameIdx, descIdx));
            return idx;
        }

        int addFieldRef(String owner, String name, String descriptor) {
            return addMemberRef(TAG_FIELDREF, fieldRefMap, owner, name, descriptor);
        }

        int addMethodRef(String owner, String name, String descriptor) {
            return addMemberRef(TAG_METHODREF, methodRefMap, owner, name, descriptor);
        }

        int addInterfaceMethodRef(String owner, String name, String descriptor) {
            return addMemberRef(TAG_INTERFACE_METHODREF, interfaceMethodRefMap, owner, name,
                    descriptor);
        }

        private int addMemberRef(int tag, Map<Long, Integer> cache, String owner, String name,
                String descriptor) {
            int ownerIdx = addClass(owner);
            int natIdx = addNameAndType(name, descriptor);
            long key = (((long) ownerIdx) << 32) | (natIdx & 0xFFFFFFFFL);
            Integer existing = cache.get(key);
            if (existing != null) {
                return existing;
            }
            int idx = nextIndex++;
            cache.put(key, idx);
            entries.add(new CpEntry(tag, null, ownerIdx, natIdx));
            return idx;
        }

        void writeTo(ByteArrayOutputStream out) throws IOException {
            finishPreAllocations();
            if (nextIndex > 0xFFFF) {
                throw new IOException("Class constant pool overflow: " + nextIndex);
            }
            writeU2(out, nextIndex);
            for (CpEntry entry : entries) {
                out.write(entry.tag);
                switch (entry.tag) {
                    case TAG_UTF8 -> writeModifiedUtf8(out, entry.stringVal);
                    case TAG_INTEGER, TAG_FLOAT -> writeU4(out, entry.intVal);
                    case TAG_LONG, TAG_DOUBLE -> writeU8(out, entry.longVal);
                    case TAG_CLASS, TAG_STRING -> writeU2(out, entry.intVal);
                    case TAG_FIELDREF, TAG_METHODREF, TAG_INTERFACE_METHODREF,
                            TAG_NAME_AND_TYPE -> {
                        writeU2(out, entry.intVal);
                        writeU2(out, (int) entry.longVal);
                    }
                    default -> throw new IOException("Unknown constant pool tag: " + entry.tag);
                }
            }
        }

        private static final class CpEntry {

            final int tag;
            final String stringVal;
            int intVal;
            final long longVal;

            CpEntry(int tag, String stringVal, int intVal, long longVal) {
                this.tag = tag;
                this.stringVal = stringVal;
                this.intVal = intVal;
                this.longVal = longVal;
            }
        }

        private record DeferredEntry(CpEntry entry, String utf8Value) {
        }
    }

    private ClassFileWriter() {
    }

    static byte[] writeClass(ConstantPoolBuilder cp, int minorVersion, int majorVersion,
            int accessFlags, String thisClass, String superClass, List<String> interfaces,
            List<FieldData> fields, List<MethodData> methods, List<AttributeData> classAttributes)
            throws IOException {
        int thisIdx = cp.addClass(thisClass);
        int superIdx = superClass == null ? 0 : cp.addClass(superClass);
        int[] ifaceIndices = new int[interfaces.size()];
        for (int i = 0; i < interfaces.size(); i++) {
            ifaceIndices[i] = cp.addClass(interfaces.get(i));
        }

        ByteArrayOutputStream body = new ByteArrayOutputStream(1024);
        writeU2(body, accessFlags & 0xFFFF);
        writeU2(body, thisIdx);
        writeU2(body, superIdx);
        writeU2(body, ifaceIndices.length);
        for (int ifaceIdx : ifaceIndices) {
            writeU2(body, ifaceIdx);
        }

        writeU2(body, fields.size());
        for (FieldData field : fields) {
            writeU2(body, field.accessFlags() & 0xFFFF);
            writeU2(body, cp.addUtf8(field.name()));
            writeU2(body, cp.addUtf8(field.descriptor()));
            writeAttributes(body, cp, field.attributes());
        }

        writeU2(body, methods.size());
        for (MethodData method : methods) {
            writeU2(body, method.accessFlags() & 0xFFFF);
            writeU2(body, cp.addUtf8(method.name()));
            writeU2(body, cp.addUtf8(method.descriptor()));
            writeAttributes(body, cp, method.attributes());
        }

        writeAttributes(body, cp, classAttributes);

        ByteArrayOutputStream out = new ByteArrayOutputStream(body.size() + 2048);
        writeU4(out, CLASSFILE_MAGIC);
        writeU2(out, minorVersion & 0xFFFF);
        writeU2(out, majorVersion & 0xFFFF);
        cp.writeTo(out);
        body.writeTo(out);
        return out.toByteArray();
    }

    static byte[] buildCodeAttribute(ConstantPoolBuilder cp, int maxStack, int maxLocals,
            byte[] codeBytes, List<ExceptionHandler> handlers, List<AttributeData> codeAttributes)
            throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream(codeBytes.length + 64);
        writeU2(out, maxStack & 0xFFFF);
        writeU2(out, maxLocals & 0xFFFF);
        writeU4(out, codeBytes.length);
        out.write(codeBytes);
        writeU2(out, handlers.size());
        for (ExceptionHandler handler : handlers) {
            writeU2(out, handler.startPc() & 0xFFFF);
            writeU2(out, handler.endPc() & 0xFFFF);
            writeU2(out, handler.handlerPc() & 0xFFFF);
            writeU2(out, handler.catchType() == null ? 0 : cp.addClass(handler.catchType()));
        }
        writeAttributes(out, cp, codeAttributes);
        return out.toByteArray();
    }

    static byte[] buildExceptionsAttribute(ConstantPoolBuilder cp, List<String> exceptionClasses) {
        ByteArrayOutputStream out = new ByteArrayOutputStream(2 + exceptionClasses.size() * 2);
        writeU2(out, exceptionClasses.size());
        for (String cls : exceptionClasses) {
            writeU2(out, cp.addClass(cls));
        }
        return out.toByteArray();
    }

    static byte[] buildLineNumberTableAttribute(List<LineNumberEntry> entries) {
        ByteArrayOutputStream out = new ByteArrayOutputStream(2 + entries.size() * 4);
        writeU2(out, entries.size());
        for (LineNumberEntry entry : entries) {
            writeU2(out, entry.startPc() & 0xFFFF);
            writeU2(out, entry.lineNumber() & 0xFFFF);
        }
        return out.toByteArray();
    }

    static byte[] buildLocalVariableTableAttribute(ConstantPoolBuilder cp,
            List<LocalVariableEntry> entries) {
        ByteArrayOutputStream out = new ByteArrayOutputStream(2 + entries.size() * 10);
        writeU2(out, entries.size());
        for (LocalVariableEntry entry : entries) {
            writeU2(out, entry.startPc() & 0xFFFF);
            writeU2(out, entry.length() & 0xFFFF);
            writeU2(out, cp.addUtf8(entry.name()));
            writeU2(out, cp.addUtf8(entry.descriptor()));
            writeU2(out, entry.index() & 0xFFFF);
        }
        return out.toByteArray();
    }

    static byte[] buildInnerClassesAttribute(ConstantPoolBuilder cp,
            List<InnerClassEntry> entries) {
        ByteArrayOutputStream out = new ByteArrayOutputStream(2 + entries.size() * 8);
        writeU2(out, entries.size());
        for (InnerClassEntry entry : entries) {
            writeU2(out, cp.addClass(entry.innerClass()));
            writeU2(out, entry.outerClass() == null ? 0 : cp.addClass(entry.outerClass()));
            writeU2(out, entry.innerName() == null ? 0 : cp.addUtf8(entry.innerName()));
            writeU2(out, entry.flags() & 0xFFFF);
        }
        return out.toByteArray();
    }

    static byte[] buildU2Attribute(int cpIndex) {
        return new byte[]{(byte) ((cpIndex >>> 8) & 0xFF), (byte) (cpIndex & 0xFF)};
    }

    static byte[] buildEnclosingMethodAttribute(ConstantPoolBuilder cp, String className,
            String methodName, String methodDesc) {
        int clsIdx = cp.addClass(className);
        int natIdx = methodName == null ? 0 : cp.addNameAndType(methodName, methodDesc);
        return new byte[]{(byte) ((clsIdx >>> 8) & 0xFF), (byte) (clsIdx & 0xFF),
                (byte) ((natIdx >>> 8) & 0xFF), (byte) (natIdx & 0xFF)};
    }

    private static void writeAttributes(ByteArrayOutputStream out, ConstantPoolBuilder cp,
            List<AttributeData> attributes) {
        writeU2(out, attributes.size());
        for (AttributeData attr : attributes) {
            writeU2(out, cp.addUtf8(attr.name()));
            writeU4(out, attr.payload().length);
            out.write(attr.payload(), 0, attr.payload().length);
        }
    }

    static void writeU2(ByteArrayOutputStream out, int value) {
        out.write((value >>> 8) & 0xFF);
        out.write(value & 0xFF);
    }

    static void writeU4(ByteArrayOutputStream out, int value) {
        out.write((value >>> 24) & 0xFF);
        out.write((value >>> 16) & 0xFF);
        out.write((value >>> 8) & 0xFF);
        out.write(value & 0xFF);
    }

    private static void writeU8(ByteArrayOutputStream out, long value) {
        writeU4(out, (int) (value >>> 32));
        writeU4(out, (int) value);
    }

    private static void writeModifiedUtf8(ByteArrayOutputStream out, String value)
            throws IOException {
        int strlen = value.length();
        int utflen = 0;
        for (int i = 0; i < strlen; i++) {
            char c = value.charAt(i);
            if (c >= 0x0001 && c <= 0x007F) {
                utflen++;
            } else if (c > 0x07FF) {
                utflen += 3;
            } else {
                utflen += 2;
            }
        }
        if (utflen > 0xFFFF) {
            throw new IOException("CONSTANT_Utf8 string exceeds 65535 bytes: " + utflen);
        }
        writeU2(out, utflen);
        for (int i = 0; i < strlen; i++) {
            char c = value.charAt(i);
            if (c >= 0x0001 && c <= 0x007F) {
                out.write(c);
            } else if (c > 0x07FF) {
                out.write(0xE0 | ((c >>> 12) & 0x0F));
                out.write(0x80 | ((c >>> 6) & 0x3F));
                out.write(0x80 | (c & 0x3F));
            } else {
                out.write(0xC0 | ((c >>> 6) & 0x1F));
                out.write(0x80 | (c & 0x3F));
            }
        }
    }
}
