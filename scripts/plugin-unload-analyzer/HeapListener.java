/**
 * Receives the records of one pass over the file (see {@link HprofWalker}). Each pass asks only
 * for the data it needs, so instance and array contents it declines are skipped, not copied.
 */
interface HeapListener {

    default boolean wantsMetadata() {
        return false;
    }

    default void string(long id, String text) {
        // only the index pass reads metadata
    }

    default void loadClass(int serial, long classId, long nameId) {
        // only the index pass reads metadata
    }

    default void stackFrame(long frameId, long methodNameId, long sourceFileId, int classSerial, int line) {
        // only the index pass reads metadata
    }

    default void stackTrace(int serial, long[] frameIds) {
        // only the index pass reads metadata
    }

    default void root(Root root) {
        // only the index pass collects roots
    }

    default void threadTrace(int threadSerial, int traceSerial) {
        // only the index pass collects thread stacks
    }

    default void classDump(ClassDump dump) {
        // not every pass needs classes
    }

    default boolean wantsFields(long objectId) {
        return false;
    }

    /**
     * @param fields the instance's field bytes, or {@code null} when {@link #wantsFields} declined
     */
    default void instance(long id, long classId, byte[] fields) {
        // not every pass needs instances
    }

    default boolean wantsElements() {
        return false;
    }

    /**
     * @param elements the element ids, or {@code null} when {@link #wantsElements} declined
     */
    default void objectArray(long id, long arrayClassId, long[] elements) {
        // not every pass needs arrays
    }

    default boolean wantsPrimitiveData(long arrayId) {
        return false;
    }

    /**
     * @param data the array's bytes, or {@code null} when {@link #wantsPrimitiveData} declined
     */
    default void primitiveArray(long id, int type, byte[] data) {
        // not every pass needs arrays
    }
}
