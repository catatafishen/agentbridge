import java.io.IOException;
import java.io.PrintStream;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Prints, for each plugin class loader that defined classes under the prefix, the shortest strong
 * path from any GC root and the shortest one that does not start on a thread stack; then the
 * stack of every thread running code under the prefix.
 */
final class Report {

    private static final String PLUGIN_CLASS_LOADER = "com.intellij.ide.plugins.cl.PluginClassLoader";
    private static final int MAX_STACK_FRAMES = 40;

    private final Path dump;
    private final HeapModel heap;
    private final String prefix;
    private final PrintStream out;

    Report(Path dump, HeapModel heap, String prefix, PrintStream out) {
        this.dump = dump;
        this.heap = heap;
        this.prefix = prefix;
        this.out = out;
    }

    void print() throws IOException {
        Map<Long, Integer> loaders = pluginLoaders();
        if (loaders.isEmpty()) {
            out.println("No " + PLUGIN_CLASS_LOADER + " defines classes under " + prefix
                + ". Pass the plugin's package prefix as the second argument.");
            return;
        }
        Map<Long, String> plugins = new PluginDescriber(dump, heap).describe(loaders.keySet());
        Paths anyRoot = Paths.search(heap, root -> true);
        Paths heapOnly = Paths.search(heap, root -> !root.isOnThreadStack());
        for (Map.Entry<Long, Integer> loader : loaders.entrySet()) {
            int index = heap.index(loader.getKey());
            out.println();
            out.println("=== " + PLUGIN_CLASS_LOADER + " @0x" + Long.toHexString(loader.getKey())
                + ": " + plugins.get(loader.getKey()) + ", " + loader.getValue() + " classes");
            out.println("Shortest strong path from any GC root:");
            printPath(anyRoot, index, true);
            out.println("Shortest strong path that does not start on a thread stack:");
            printPath(heapOnly, index, false);
        }
        printThreads();
    }

    /**
     * Loaders of classes under the prefix, with how many classes each defined.
     */
    private Map<Long, Integer> pluginLoaders() {
        Map<Long, Integer> loaders = new LinkedHashMap<>();
        for (ClassDump dump : heap.classes.values()) {
            if (!heap.className(dump.id).startsWith(prefix)) continue;
            int loader = heap.index(dump.loaderId);
            if (loader >= 0 && PLUGIN_CLASS_LOADER.equals(heap.typeName(loader))) {
                loaders.merge(dump.loaderId, 1, Integer::sum);
            }
        }
        return loaders;
    }

    private void printPath(Paths paths, int target, boolean withStack) {
        if (!paths.reaches(target)) {
            out.println("  none");
            return;
        }
        Root root = heap.roots.get(paths.rootOf(target));
        String thread = root.isOnThreadStack() ? ", thread " + root.threadSerial() : "";
        String frame = root.frame() >= 0 ? ", frame " + root.frame() : "";
        out.println("  root: " + root.kindName() + thread + frame);
        if (withStack && root.isOnThreadStack()) printStack(root.threadSerial(), root.frame());
        List<Integer> path = paths.pathTo(target);
        for (int k = 0; k < path.size(); k++) {
            int node = path.get(k);
            String edge = k == 0 ? "" : "--[" + heap.graph().labelName(paths.edgeLabel(node)) + "]--> ";
            out.println("    " + edge + heap.typeName(node) + " @0x" + Long.toHexString(heap.id(node)));
        }
    }

    private void printStack(int threadSerial, int markedFrame) {
        long[] frames = stackOf(threadSerial);
        if (frames.length == 0) return;
        out.println("  thread " + threadSerial + " stack" + (markedFrame >= 0 ? " (>> marks the root's frame)" : "") + ":");
        for (int i = 0; i < Math.min(frames.length, MAX_STACK_FRAMES); i++) {
            out.println((i == markedFrame ? "   >> " : "      ") + heap.frame(frames[i]));
        }
    }

    private long[] stackOf(int threadSerial) {
        Integer trace = heap.traceByThread.get(threadSerial);
        long[] frames = trace == null ? null : heap.traces.get(trace);
        return frames == null ? new long[0] : frames;
    }

    private void printThreads() {
        out.println();
        out.println("=== Threads running code under " + prefix);
        for (Integer thread : heap.traceByThread.keySet()) {
            boolean ours = Arrays.stream(stackOf(thread)).anyMatch(f -> heap.frame(f).startsWith(prefix));
            if (!ours) continue;
            out.println();
            printStack(thread, -1);
        }
    }
}
