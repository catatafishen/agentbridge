/**
 * A class from the heap dump: its superclass, loader, static references and instance fields.
 */
final class ClassDump {

    /**
     * An instance field; {@code weak} marks {@code Reference.referent}, which retains nothing.
     */
    record Field(String name, int type, boolean weak) {
    }

    final long id;
    final long superId;
    final long loaderId;
    final long[] fieldNameIds;
    final byte[] fieldTypes;
    final long[] referenceIds;
    /**
     * Name of each static field in {@link #referenceIds}, or 0 for a constant pool entry.
     */
    final long[] referenceNameIds;
    /**
     * All instance fields in dump order: this class's own, then each superclass's. Set once every
     * class has been read, by {@link HeapModel}.
     */
    Field[] layout;

    ClassDump(long id, long superId, long loaderId, long[] fieldNameIds, byte[] fieldTypes,
              long[] referenceIds, long[] referenceNameIds) {
        this.id = id;
        this.superId = superId;
        this.loaderId = loaderId;
        this.fieldNameIds = fieldNameIds;
        this.fieldTypes = fieldTypes;
        this.referenceIds = referenceIds;
        this.referenceNameIds = referenceNameIds;
    }
}
