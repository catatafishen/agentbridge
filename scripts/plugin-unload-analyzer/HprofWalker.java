import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * Reads an HPROF file once, from start to end, and hands each record to a {@link HeapListener}.
 */
final class HprofWalker {

    private HprofWalker() {
    }

    static void walk(Path file, HeapListener listener) throws IOException {
        try (HprofInput in = new HprofInput(file)) {
            for (int tag = in.nextTag(); tag >= 0; tag = in.nextTag()) {
                in.u4(); // microseconds since the dump started
                long length = Integer.toUnsignedLong(in.u4());
                if (tag == Hprof.TAG_HEAP_DUMP || tag == Hprof.TAG_HEAP_DUMP_SEGMENT) {
                    readHeap(in, length, listener);
                } else if (listener.wantsMetadata() && isMetadata(tag)) {
                    readMetadata(in, tag, length, listener);
                } else {
                    in.skip(length);
                }
            }
        }
    }

    private static boolean isMetadata(int tag) {
        return tag == Hprof.TAG_STRING || tag == Hprof.TAG_LOAD_CLASS
            || tag == Hprof.TAG_STACK_FRAME || tag == Hprof.TAG_STACK_TRACE;
    }

    private static void readMetadata(HprofInput in, int tag, long length, HeapListener listener) throws IOException {
        switch (tag) {
            case Hprof.TAG_STRING -> {
                long id = in.id();
                listener.string(id, new String(in.bytes((int) (length - in.idSize())), StandardCharsets.UTF_8));
            }
            case Hprof.TAG_LOAD_CLASS -> {
                int serial = in.u4();
                long classId = in.id();
                in.u4(); // stack trace serial
                listener.loadClass(serial, classId, in.id());
            }
            case Hprof.TAG_STACK_FRAME -> {
                long frameId = in.id();
                long methodNameId = in.id();
                in.id(); // method signature
                long sourceFileId = in.id();
                int classSerial = in.u4();
                listener.stackFrame(frameId, methodNameId, sourceFileId, classSerial, in.u4());
            }
            case Hprof.TAG_STACK_TRACE -> {
                int serial = in.u4();
                in.u4(); // thread serial
                long[] frameIds = new long[in.u4()];
                for (int i = 0; i < frameIds.length; i++) frameIds[i] = in.id();
                listener.stackTrace(serial, frameIds);
            }
            default -> throw new IllegalArgumentException("Not a metadata tag: " + tag);
        }
    }

    private static void readHeap(HprofInput in, long length, HeapListener listener) throws IOException {
        long end = in.position() + length;
        while (in.position() < end) {
            int subTag = in.u1();
            switch (subTag) {
                case Hprof.ROOT_UNKNOWN, Hprof.ROOT_STICKY_CLASS, Hprof.ROOT_MONITOR_USED ->
                    listener.root(new Root(in.id(), subTag, 0, -1));
                case Hprof.ROOT_JNI_GLOBAL -> {
                    long id = in.id();
                    in.id(); // JNI global reference id
                    listener.root(new Root(id, subTag, 0, -1));
                }
                case Hprof.ROOT_JNI_LOCAL, Hprof.ROOT_JAVA_FRAME -> {
                    long id = in.id();
                    int thread = in.u4();
                    listener.root(new Root(id, subTag, thread, in.u4()));
                }
                case Hprof.ROOT_NATIVE_STACK, Hprof.ROOT_THREAD_BLOCK -> {
                    long id = in.id();
                    listener.root(new Root(id, subTag, in.u4(), -1));
                }
                case Hprof.ROOT_THREAD_OBJECT -> {
                    long id = in.id();
                    int thread = in.u4();
                    listener.root(new Root(id, subTag, thread, -1));
                    listener.threadTrace(thread, in.u4());
                }
                case Hprof.CLASS_DUMP -> listener.classDump(readClassDump(in));
                case Hprof.INSTANCE_DUMP -> readInstance(in, listener);
                case Hprof.OBJECT_ARRAY_DUMP -> readObjectArray(in, listener);
                case Hprof.PRIMITIVE_ARRAY_DUMP -> readPrimitiveArray(in, listener);
                default -> throw new IOException("Unknown heap dump sub-record 0x" + Integer.toHexString(subTag)
                    + " at byte " + in.position() + "; the dump may be truncated");
            }
        }
    }

    private static ClassDump readClassDump(HprofInput in) throws IOException {
        long id = in.id();
        in.u4(); // stack trace serial
        long superId = in.id();
        long loaderId = in.id();
        in.skip(4L * in.idSize()); // signers, protection domain, two reserved ids
        in.u4(); // instance size
        List<Long> referenceIds = new ArrayList<>();
        List<Long> referenceNameIds = new ArrayList<>();
        int constantPoolSize = in.u2();
        for (int i = 0; i < constantPoolSize; i++) {
            in.u2(); // constant pool index
            readStaticValue(in, 0L, referenceIds, referenceNameIds);
        }
        int staticCount = in.u2();
        for (int i = 0; i < staticCount; i++) {
            readStaticValue(in, in.id(), referenceIds, referenceNameIds);
        }
        int fieldCount = in.u2();
        long[] fieldNameIds = new long[fieldCount];
        byte[] fieldTypes = new byte[fieldCount];
        for (int i = 0; i < fieldCount; i++) {
            fieldNameIds[i] = in.id();
            fieldTypes[i] = (byte) in.u1();
        }
        return new ClassDump(id, superId, loaderId, fieldNameIds, fieldTypes,
            referenceIds.stream().mapToLong(Long::longValue).toArray(),
            referenceNameIds.stream().mapToLong(Long::longValue).toArray());
    }

    private static void readStaticValue(HprofInput in, long nameId, List<Long> referenceIds,
                                        List<Long> referenceNameIds) throws IOException {
        int type = in.u1();
        if (type == Hprof.TYPE_OBJECT) {
            referenceIds.add(in.id());
            referenceNameIds.add(nameId);
        } else {
            in.skip(in.sizeOf(type));
        }
    }

    private static void readInstance(HprofInput in, HeapListener listener) throws IOException {
        long id = in.id();
        in.u4(); // stack trace serial
        long classId = in.id();
        int size = in.u4();
        if (listener.wantsFields(id)) {
            listener.instance(id, classId, in.bytes(size));
        } else {
            in.skip(size);
            listener.instance(id, classId, null);
        }
    }

    private static void readObjectArray(HprofInput in, HeapListener listener) throws IOException {
        long id = in.id();
        in.u4(); // stack trace serial
        int length = in.u4();
        long arrayClassId = in.id();
        if (listener.wantsElements()) {
            long[] elements = new long[length];
            for (int i = 0; i < length; i++) elements[i] = in.id();
            listener.objectArray(id, arrayClassId, elements);
        } else {
            in.skip((long) length * in.idSize());
            listener.objectArray(id, arrayClassId, null);
        }
    }

    private static void readPrimitiveArray(HprofInput in, HeapListener listener) throws IOException {
        long id = in.id();
        in.u4(); // stack trace serial
        int length = in.u4();
        int type = in.u1();
        long size = (long) length * in.sizeOf(type);
        if (listener.wantsPrimitiveData(id)) {
            listener.primitiveArray(id, type, in.bytes((int) size));
        } else {
            in.skip(size);
            listener.primitiveArray(id, type, null);
        }
    }
}
