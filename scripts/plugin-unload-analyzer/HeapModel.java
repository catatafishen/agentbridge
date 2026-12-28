import java.io.IOException;
import java.io.PrintStream;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * Everything the analysis needs from a dump, built in two passes: the first indexes metadata,
 * roots, classes and object ids; the second, once every class layout is known, reads the strong
 * references into a {@link Graph}. Objects are numbered by their position in the sorted id array.
 */
final class HeapModel {

    final int idSize;
    final Map<Long, String> strings = new HashMap<>();
    final Map<Long, String> classNames = new HashMap<>();
    final Map<Integer, Long> classIdsBySerial = new HashMap<>();
    final Map<Long, ClassDump> classes = new HashMap<>();
    final List<Root> roots = new ArrayList<>();
    /**
     * Stack trace serial of each thread, by thread serial; sorted so output is stable.
     */
    final Map<Integer, Integer> traceByThread = new TreeMap<>();
    final Map<Integer, long[]> traces = new HashMap<>();
    final Map<Long, String> frames = new HashMap<>();
    private long[] ids = new long[1 << 20];
    private int count;
    /**
     * Per object: its class id, or minus the HPROF basic type for a primitive array.
     */
    private long[] typeOf;
    private Graph graph;

    private HeapModel(int idSize) {
        this.idSize = idSize;
    }

    static HeapModel load(Path file, PrintStream log) throws IOException {
        HeapModel model = new HeapModel(HprofInput.readIdSize(file));
        HprofWalker.walk(file, model.new IndexPass());
        model.finishIndex();
        log.println("Indexed " + model.count + " objects, " + model.classes.size() + " classes");
        EdgePass edges = model.new EdgePass();
        HprofWalker.walk(file, edges);
        model.graph = edges.builder.build(model.count);
        log.println("Read " + edges.builder.size() + " strong references");
        return model;
    }

    int count() {
        return count;
    }

    Graph graph() {
        return graph;
    }

    /**
     * The object's index, or -1 for null and for ids the dump does not contain.
     */
    int index(long id) {
        if (id == 0) return -1;
        int i = Arrays.binarySearch(ids, 0, count, id);
        return i < 0 ? -1 : i;
    }

    long id(int index) {
        return ids[index];
    }

    String className(long classId) {
        String name = classNames.get(classId);
        return name == null ? "<unknown class 0x" + Long.toHexString(classId) + ">" : name;
    }

    String typeName(int index) {
        long type = typeOf[index];
        if (type < 0) return Hprof.primitiveArrayName((int) -type);
        if (type == ids[index] && classes.containsKey(type)) return "class " + className(type);
        return className(type);
    }

    String frame(long frameId) {
        String frame = frames.get(frameId);
        return frame == null ? "<unknown frame>" : frame;
    }

    /**
     * Decodes an instance's fields by name; a subclass field shadows a superclass field of the
     * same name. Object fields hold the referenced id, primitive fields their raw bits.
     */
    Map<String, Long> decodeFields(long classId, byte[] data) {
        Map<String, Long> values = new HashMap<>();
        int offset = 0;
        for (ClassDump.Field field : layoutOf(classId)) {
            int size = Hprof.sizeOf(field.type(), idSize);
            values.putIfAbsent(field.name(), Hprof.readBigEndian(data, offset, size));
            offset += size;
        }
        return values;
    }

    private ClassDump.Field[] layoutOf(long classId) {
        ClassDump dump = classes.get(classId);
        if (dump == null) {
            throw new IllegalStateException("Instance of class 0x" + Long.toHexString(classId)
                + ", which the dump does not contain");
        }
        return dump.layout;
    }

    private void addId(long id) {
        if (count == ids.length) ids = Arrays.copyOf(ids, count * 2);
        ids[count++] = id;
    }

    private void finishIndex() {
        Arrays.sort(ids, 0, count);
        typeOf = new long[count];
        for (ClassDump dump : classes.values()) dump.layout = computeLayout(dump);
    }

    private ClassDump.Field[] computeLayout(ClassDump dump) {
        List<ClassDump.Field> fields = new ArrayList<>();
        for (ClassDump c = dump; c != null; c = classes.get(c.superId)) {
            boolean isReference = "java.lang.ref.Reference".equals(classNames.get(c.id));
            for (int i = 0; i < c.fieldNameIds.length; i++) {
                String name = strings.getOrDefault(c.fieldNameIds[i], "<unknown field>");
                fields.add(new ClassDump.Field(name, c.fieldTypes[i], isReference && "referent".equals(name)));
            }
        }
        return fields.toArray(ClassDump.Field[]::new);
    }

    /**
     * First pass: metadata, roots, classes and every object id.
     */
    private final class IndexPass implements HeapListener {
        @Override
        public boolean wantsMetadata() {
            return true;
        }

        @Override
        public void string(long id, String text) {
            strings.put(id, text);
        }

        @Override
        public void loadClass(int serial, long classId, long nameId) {
            classNames.put(classId, strings.getOrDefault(nameId, "<unknown>").replace('/', '.'));
            classIdsBySerial.put(serial, classId);
        }

        @Override
        public void stackFrame(long frameId, long methodNameId, long sourceFileId, int classSerial, int line) {
            Long classId = classIdsBySerial.get(classSerial);
            String owner = classId == null ? "<unknown class>" : className(classId);
            frames.put(frameId, owner + "." + strings.get(methodNameId)
                + "(" + strings.get(sourceFileId) + ":" + line + ")");
        }

        @Override
        public void stackTrace(int serial, long[] frameIds) {
            traces.put(serial, frameIds);
        }

        @Override
        public void root(Root root) {
            roots.add(root);
        }

        @Override
        public void threadTrace(int threadSerial, int traceSerial) {
            traceByThread.put(threadSerial, traceSerial);
        }

        @Override
        public void classDump(ClassDump dump) {
            addId(dump.id);
            classes.put(dump.id, dump);
        }

        @Override
        public void instance(long id, long classId, byte[] fields) {
            addId(id);
        }

        @Override
        public void objectArray(long id, long arrayClassId, long[] elements) {
            addId(id);
        }

        @Override
        public void primitiveArray(long id, int type, byte[] data) {
            addId(id);
        }
    }

    /**
     * Second pass: every strong reference, and each object's type.
     */
    private final class EdgePass implements HeapListener {
        final Graph.Builder builder = new Graph.Builder();
        private final int classLabel = builder.label("<class>");
        private final int superLabel = builder.label("<superclass>");
        private final int loaderLabel = builder.label("<class loader>");
        private final int constantPoolLabel = builder.label("<constant pool>");

        private void edge(int source, long targetId, int label) {
            int target = index(targetId);
            if (source >= 0 && target >= 0) builder.add(source, target, label);
        }

        @Override
        public void classDump(ClassDump dump) {
            int i = index(dump.id);
            typeOf[i] = dump.id;
            edge(i, dump.superId, superLabel);
            edge(i, dump.loaderId, loaderLabel);
            for (int k = 0; k < dump.referenceIds.length; k++) {
                long nameId = dump.referenceNameIds[k];
                int label = nameId == 0 ? constantPoolLabel
                    : builder.label("static " + strings.getOrDefault(nameId, "<unknown field>"));
                edge(i, dump.referenceIds[k], label);
            }
        }

        @Override
        public boolean wantsFields(long objectId) {
            return true;
        }

        @Override
        public void instance(long id, long classId, byte[] fields) {
            int i = index(id);
            typeOf[i] = classId;
            edge(i, classId, classLabel);
            int offset = 0;
            for (ClassDump.Field field : layoutOf(classId)) {
                int size = Hprof.sizeOf(field.type(), idSize);
                if (field.type() == Hprof.TYPE_OBJECT && !field.weak()) {
                    edge(i, Hprof.readBigEndian(fields, offset, size), builder.label(field.name()));
                }
                offset += size;
            }
        }

        @Override
        public boolean wantsElements() {
            return true;
        }

        @Override
        public void objectArray(long id, long arrayClassId, long[] elements) {
            int i = index(id);
            typeOf[i] = arrayClassId;
            for (int k = 0; k < elements.length; k++) edge(i, elements[k], Graph.arrayIndexLabel(k));
        }

        @Override
        public void primitiveArray(long id, int type, byte[] data) {
            typeOf[index(id)] = -type;
        }
    }
}
