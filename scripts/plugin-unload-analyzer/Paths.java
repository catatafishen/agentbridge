import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.function.Predicate;

/**
 * Breadth-first search over strong references from the selected GC roots, so every path it
 * returns is a shortest one.
 */
final class Paths {

    private static final int UNREACHED = -2;
    private static final int IS_ROOT = -1;

    private final int[] parent;
    private final int[] edgeLabel;
    private final int[] rootOf;

    private Paths(int count) {
        parent = new int[count];
        edgeLabel = new int[count];
        rootOf = new int[count];
        Arrays.fill(parent, UNREACHED);
    }

    static Paths search(HeapModel heap, Predicate<Root> includeRoot) {
        Paths paths = new Paths(heap.count());
        int[] queue = new int[heap.count()];
        int head = 0;
        int tail = 0;
        for (int r = 0; r < heap.roots.size(); r++) {
            Root root = heap.roots.get(r);
            int i = heap.index(root.objectId());
            if (i < 0 || !includeRoot.test(root) || paths.parent[i] != UNREACHED) continue;
            paths.parent[i] = IS_ROOT;
            paths.rootOf[i] = r;
            queue[tail++] = i;
        }
        Graph graph = heap.graph();
        while (head < tail) {
            int node = queue[head++];
            for (int e = graph.offsets[node]; e < graph.offsets[node + 1]; e++) {
                int next = graph.targets[e];
                if (paths.parent[next] != UNREACHED) continue;
                paths.parent[next] = node;
                paths.edgeLabel[next] = graph.labels[e];
                paths.rootOf[next] = paths.rootOf[node];
                queue[tail++] = next;
            }
        }
        return paths;
    }

    boolean reaches(int index) {
        return parent[index] != UNREACHED;
    }

    /**
     * Index into {@link HeapModel#roots} of the root the path to this object starts at.
     */
    int rootOf(int index) {
        return rootOf[index];
    }

    /**
     * Label of the edge that leads to this object on its path.
     */
    int edgeLabel(int index) {
        return edgeLabel[index];
    }

    /**
     * Objects from the root to {@code target}, both included.
     */
    List<Integer> pathTo(int target) {
        List<Integer> path = new ArrayList<>();
        for (int node = target; node != IS_ROOT; node = parent[node]) path.add(node);
        Collections.reverse(path);
        return path;
    }
}
