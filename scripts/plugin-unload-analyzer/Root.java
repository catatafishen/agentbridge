/**
 * A GC root from the heap dump.
 *
 * @param threadSerial the owning thread for stack roots, otherwise 0
 * @param frame        the stack frame index for Java frame and JNI local roots, otherwise -1
 */
record Root(long objectId, int kind, int threadSerial, int frame) {

    boolean isOnThreadStack() {
        return kind == Hprof.ROOT_JNI_LOCAL || kind == Hprof.ROOT_JAVA_FRAME || kind == Hprof.ROOT_NATIVE_STACK
            || kind == Hprof.ROOT_THREAD_BLOCK || kind == Hprof.ROOT_THREAD_OBJECT;
    }

    String kindName() {
        return switch (kind) {
            case Hprof.ROOT_UNKNOWN -> "unknown";
            case Hprof.ROOT_JNI_GLOBAL -> "JNI global";
            case Hprof.ROOT_JNI_LOCAL -> "JNI local";
            case Hprof.ROOT_JAVA_FRAME -> "Java stack frame";
            case Hprof.ROOT_NATIVE_STACK -> "native stack";
            case Hprof.ROOT_STICKY_CLASS -> "system class";
            case Hprof.ROOT_THREAD_BLOCK -> "thread block";
            case Hprof.ROOT_MONITOR_USED -> "monitor in use";
            case Hprof.ROOT_THREAD_OBJECT -> "thread object";
            default -> "0x" + Integer.toHexString(kind);
        };
    }
}
