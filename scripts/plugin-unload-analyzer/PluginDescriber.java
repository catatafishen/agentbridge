import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

/**
 * Names each {@code PluginClassLoader}'s plugin from its {@code pluginDescriptor} field: the
 * descriptor's {@code name} and {@code version}. That tells the loader of the version being
 * unloaded from the loader of the one just installed. Each step costs one more pass over the
 * file, because a pass can only collect objects whose ids an earlier one found.
 */
final class PluginDescriber {

    private final Path file;
    private final HeapModel heap;

    PluginDescriber(Path file, HeapModel heap) {
        this.file = file;
        this.heap = heap;
    }

    Map<Long, String> describe(Collection<Long> loaderIds) throws IOException {
        Map<Long, Map<String, Long>> loaders = readFields(new HashSet<>(loaderIds));
        Map<Long, Long> descriptorOf = new HashMap<>();
        for (Long loaderId : loaderIds) {
            Long descriptor = loaders.getOrDefault(loaderId, Map.of()).get("pluginDescriptor");
            if (descriptor != null && descriptor != 0) descriptorOf.put(loaderId, descriptor);
        }
        Map<Long, Map<String, Long>> descriptors = readFields(new HashSet<>(descriptorOf.values()));
        Set<Long> stringIds = new HashSet<>();
        for (Map<String, Long> fields : descriptors.values()) {
            addIfPresent(stringIds, fields.get("name"));
            addIfPresent(stringIds, fields.get("version"));
        }
        Map<Long, String> texts = readStrings(stringIds);
        Map<Long, String> result = new HashMap<>();
        for (Long loaderId : loaderIds) {
            Long descriptorId = descriptorOf.get(loaderId);
            Map<String, Long> fields = descriptorId == null ? null : descriptors.get(descriptorId);
            if (fields == null) {
                result.put(loaderId, "<unknown plugin: PluginClassLoader.pluginDescriptor not found>");
                continue;
            }
            result.put(loaderId, texts.getOrDefault(fields.get("name"), "<unknown name>") + " "
                + texts.getOrDefault(fields.get("version"), "<unknown version>")
                + " (" + heap.typeName(heap.index(descriptorId)) + ")");
        }
        return result;
    }

    private static void addIfPresent(Set<Long> ids, Long id) {
        if (id != null && id != 0) ids.add(id);
    }

    private Map<Long, Map<String, Long>> readFields(Set<Long> ids) throws IOException {
        Map<Long, Map<String, Long>> result = new HashMap<>();
        if (ids.isEmpty()) return result;
        HprofWalker.walk(file, new HeapListener() {
            @Override
            public boolean wantsFields(long objectId) {
                return ids.contains(objectId);
            }

            @Override
            public void instance(long id, long classId, byte[] fields) {
                if (fields != null) result.put(id, heap.decodeFields(classId, fields));
            }
        });
        return result;
    }

    /**
     * Decodes {@code java.lang.String} instances from their {@code value} array and {@code coder}.
     */
    private Map<Long, String> readStrings(Set<Long> stringIds) throws IOException {
        Map<Long, Map<String, Long>> strings = readFields(stringIds);
        Set<Long> arrayIds = new HashSet<>();
        for (Map<String, Long> fields : strings.values()) addIfPresent(arrayIds, fields.get("value"));
        Map<Long, byte[]> arrays = new HashMap<>();
        if (!arrayIds.isEmpty()) {
            HprofWalker.walk(file, new HeapListener() {
                @Override
                public boolean wantsPrimitiveData(long arrayId) {
                    return arrayIds.contains(arrayId);
                }

                @Override
                public void primitiveArray(long id, int type, byte[] data) {
                    if (data != null) arrays.put(id, data);
                }
            });
        }
        Map<Long, String> result = new HashMap<>();
        strings.forEach((id, fields) -> {
            byte[] value = arrays.get(fields.get("value"));
            if (value == null) return;
            boolean utf16 = fields.getOrDefault("coder", 0L) == 1;
            // byte[] contents are dumped as they are in memory, and a UTF16 String keeps its chars in
            // the platform's byte order: little-endian on every platform the IDE runs on.
            result.put(id, new String(value, utf16 ? StandardCharsets.UTF_16LE : StandardCharsets.ISO_8859_1));
        });
        return result;
    }
}
