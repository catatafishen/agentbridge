/**
 * Record tags and basic types of the HPROF binary format that HotSpot writes.
 */
final class Hprof {

    static final int TAG_STRING = 0x01;
    static final int TAG_LOAD_CLASS = 0x02;
    static final int TAG_STACK_FRAME = 0x04;
    static final int TAG_STACK_TRACE = 0x05;
    static final int TAG_HEAP_DUMP = 0x0C;
    static final int TAG_HEAP_DUMP_SEGMENT = 0x1C;

    static final int ROOT_UNKNOWN = 0xFF;
    static final int ROOT_JNI_GLOBAL = 0x01;
    static final int ROOT_JNI_LOCAL = 0x02;
    static final int ROOT_JAVA_FRAME = 0x03;
    static final int ROOT_NATIVE_STACK = 0x04;
    static final int ROOT_STICKY_CLASS = 0x05;
    static final int ROOT_THREAD_BLOCK = 0x06;
    static final int ROOT_MONITOR_USED = 0x07;
    static final int ROOT_THREAD_OBJECT = 0x08;
    static final int CLASS_DUMP = 0x20;
    static final int INSTANCE_DUMP = 0x21;
    static final int OBJECT_ARRAY_DUMP = 0x22;
    static final int PRIMITIVE_ARRAY_DUMP = 0x23;

    static final int TYPE_OBJECT = 2;

    private Hprof() {
    }

    /**
     * Size in bytes of a value of the given basic type.
     */
    static int sizeOf(int type, int idSize) {
        return switch (type) {
            case TYPE_OBJECT -> idSize;
            case 4, 8 -> 1; // boolean, byte
            case 5, 9 -> 2; // char, short
            case 6, 10 -> 4; // float, int
            case 7, 11 -> 8; // double, long
            default -> throw new IllegalStateException("Unknown HPROF basic type " + type);
        };
    }

    static String primitiveArrayName(int type) {
        return switch (type) {
            case 4 -> "boolean[]";
            case 5 -> "char[]";
            case 6 -> "float[]";
            case 7 -> "double[]";
            case 8 -> "byte[]";
            case 9 -> "short[]";
            case 10 -> "int[]";
            case 11 -> "long[]";
            default -> "<primitive type " + type + ">[]";
        };
    }

    static long readBigEndian(byte[] data, int offset, int size) {
        long value = 0;
        for (int i = 0; i < size; i++) value = (value << 8) | (data[offset + i] & 0xff);
        return value;
    }
}
