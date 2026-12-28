import java.io.IOException;
import java.io.PrintStream;
import java.nio.file.Path;

/**
 * Finds what keeps a plugin's class loader alive in the heap dump IntelliJ writes when a dynamic
 * unload fails ({@code ~/unload-<plugin id>-<date>.hprof}).
 * <p>
 * IntelliJ's own "Snapshot analysis result" in idea.log shows a single path, and that path can run
 * through a weak or phantom reference (a {@code Cleaner} entry, for example), which retains
 * nothing. This tool treats {@code Reference.referent} as weak and reports every strong holder;
 * see {@link Report} for what it prints and {@code docs/PLUGIN-UNLOAD-DEBUGGING.md} for how to read it.
 * <p>
 * Needs Java 22 or later, whose source launcher compiles the other files of this directory too:
 * <pre>java -Xmx16g scripts/plugin-unload-analyzer/PluginUnloadAnalyzer.java dump.hprof [package-prefix]</pre>
 */
public final class PluginUnloadAnalyzer {

    private static final String DEFAULT_PREFIX = "com.github.catatafishen.";

    private PluginUnloadAnalyzer() {
    }

    public static void main(String[] args) throws IOException {
        PrintStream out = System.out;
        if (args.length < 1 || args.length > 2) {
            out.println("Usage: java -Xmx16g PluginUnloadAnalyzer.java <dump.hprof> [package-prefix]");
            out.println("The default package prefix is " + DEFAULT_PREFIX);
            System.exit(2);
        }
        Path dump = Path.of(args[0]);
        String prefix = args.length == 2 ? args[1] : DEFAULT_PREFIX;
        HeapModel heap = HeapModel.load(dump, out);
        new Report(dump, heap, prefix, out).print();
    }
}
