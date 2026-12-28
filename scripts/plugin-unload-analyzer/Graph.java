import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * The heap's strong references in compressed sparse row form: the edges leaving node {@code n}
 * are {@code offsets[n]} up to {@code offsets[n + 1]}. A negative label is an array index.
 */
final class Graph {

    final int[] offsets;
    final int[] targets;
    final int[] labels;
    private final List<String> labelNames;

    private Graph(int[] offsets, int[] targets, int[] labels, List<String> labelNames) {
        this.offsets = offsets;
        this.targets = targets;
        this.labels = labels;
        this.labelNames = labelNames;
    }

    String labelName(int label) {
        return label >= 0 ? labelNames.get(label) : "[" + (-label - 1) + "]";
    }

    static int arrayIndexLabel(int index) {
        return -index - 1;
    }

    /**
     * Collects edges in any order, then sorts them into a {@link Graph}.
     */
    static final class Builder {
        private int[] from = new int[1 << 22];
        private int[] to = new int[1 << 22];
        private int[] label = new int[1 << 22];
        private int size;
        private final List<String> labelNames = new ArrayList<>();
        private final Map<String, Integer> labelIds = new HashMap<>();

        int label(String name) {
            return labelIds.computeIfAbsent(name, n -> {
                labelNames.add(n);
                return labelNames.size() - 1;
            });
        }

        void add(int source, int target, int edgeLabel) {
            if (size == from.length) {
                int capacity = size * 2;
                from = Arrays.copyOf(from, capacity);
                to = Arrays.copyOf(to, capacity);
                label = Arrays.copyOf(label, capacity);
            }
            from[size] = source;
            to[size] = target;
            label[size] = edgeLabel;
            size++;
        }

        int size() {
            return size;
        }

        Graph build(int nodeCount) {
            int[] offsets = new int[nodeCount + 1];
            for (int i = 0; i < size; i++) offsets[from[i] + 1]++;
            for (int i = 0; i < nodeCount; i++) offsets[i + 1] += offsets[i];
            int[] next = Arrays.copyOf(offsets, nodeCount);
            int[] targets = new int[size];
            int[] labels = new int[size];
            for (int i = 0; i < size; i++) {
                int slot = next[from[i]]++;
                targets[slot] = to[i];
                labels[slot] = label[i];
            }
            return new Graph(offsets, targets, labels, labelNames);
        }
    }
}
