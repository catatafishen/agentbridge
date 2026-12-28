# Debugging a Failed Plugin Unload

When a new version of the plugin is installed, IntelliJ unloads the old one without a restart. If anything still holds
the old version's class loader, the unload fails, IntelliJ asks for a restart, and it writes a heap dump. This page is
the procedure for finding the holder.

## Symptoms

- After an install or update, the IDE says it must restart to finish.
- `idea.log` contains:

  ```
  WARN  AwaitClassloaderUnloadStrategy: Plugins that were expected to unload but are still referenced: ...
  SEVERE AwaitClassloaderUnloadStrategy: Snapshot analysis result: Root 1: ...
  INFO  AwaitClassloaderUnloadStrategy: Plugin com.github.catatafishen.ideagentforcopilot is not unload-safe because
        class loader cannot be unloaded. Memory snapshot created at ~/unload-com.github.catatafishen.ideagentforcopilot-<date>.hprof
  ```

  `read_ide_log` with `filter: "AwaitClassloaderUnloadStrategy|DynamicPlugins"` finds these lines.

## Do not trust the "Snapshot analysis result"

IntelliJ prints one path from a GC root to the class loader, and that path may run through a weak or phantom reference.
The failure on 2026-12-28 was reported as:

```
ROOT: Local JNI → java.io.FileDescriptor → Process$PipeInputStream → NioChannelCleanable
  → CleanerImpl$CleanableList$Node → PhantomCleanable[] → CleanerImpl$PhantomCleanableRef
  * referent: PluginClassLoader
```

A `PhantomReference` keeps nothing alive, so this path explains nothing. The real holders were different (see the
example below). Always find the strong paths yourself.

## Run the analyzer

`scripts/plugin-unload-analyzer/` reads the dump, ignores `Reference.referent`, and prints the strong paths. It needs
Java 22 or later, whose source launcher compiles a multi-file program on the fly, so nothing needs building. The JBR
that ships with the IDE is new enough:

```bash
JAVA=<IDE install dir>/jbr/bin/java   # e.g. ~/.local/share/JetBrains/Toolbox/apps/intellij-idea-ultimate/jbr/bin/java
$JAVA -Xmx16g scripts/plugin-unload-analyzer/PluginUnloadAnalyzer.java \
    ~/unload-com.github.catatafishen.ideagentforcopilot-<date>.hprof > .agent-work/unload-report.txt
```

- The optional second argument is the package prefix that identifies the plugin's classes (default
  `com.github.catatafishen.`).
- Give it about 2.5 times the dump size in heap: a 1.6 GB dump with 18 million objects ran in `-Xmx4g` in under 20
  seconds. `-Xmx16g` covers the largest dumps seen so far (5 GB). The tool reads the file several times, so a warm page
  cache helps.
- Run it from a terminal (`run_in_terminal`), not `run_command`, if the dump is large, since it can take longer than
  `run_command`'s timeout.

## Read the report

For every `PluginClassLoader` that defined classes under the prefix, the report gives the plugin name and version.
The dump usually holds two: the old version, which failed to unload, and the new one, which is in use and reachable.
**Only the old version's paths matter.**

For each loader it prints:

1. **Shortest strong path from any GC root.** If the root is a thread stack frame, the thread's stack is printed with
   `>>` on the frame that holds the reference. A thread that never ends keeps the loader alive whatever else is fixed.
2. **Shortest strong path that does not start on a thread stack.** This shows a holder in the heap, such as a static
   field or a listener list, which would remain even if every thread finished. Fix both kinds.

The report ends with the stack of every thread running the plugin's code. Look for threads blocked in the same
methods: a deadlock shows as two threads, each inside a `synchronized` method that the other is trying to enter, with
more threads queued behind them.

## Common causes

| What the path shows | Typical cause | Fix |
|---|---|---|
| A thread stack frame in plugin code, blocked | Deadlock or a wait without a timeout | Fix the lock order; never call listeners while holding a lock |
| A pooled or scheduled task's lambda | A task that was never cancelled | Cancel it in `dispose()`, or tie it to a `Disposable` or `CoroutineScope` |
| A platform listener list, message bus or extension point | A listener registered without a parent `Disposable` | Register with the service or project as the parent `Disposable` |
| `static` field of a platform or JDK class | A cache or singleton that captured a plugin object | Avoid handing it plugin objects; if unavoidable, clear it on unload |
| `Throwable.backtrace` of a static exception | A platform singleton exception created while plugin code was on the stack | Not fixable in the plugin; report it to JetBrains |
| `Thread.contextClassLoader` | A thread the plugin created, or one started from plugin code | Stop the thread on dispose; do not create long-lived threads |

## Example: 2026-12-28

The report for build `0.0.0-dev-20261226-2208-9949082da` showed two independent holders:

- **Deadlock.** One thread was in `WebActivityRoutes.flush()`, which holds the `WebActivityRoutes` monitor and was
  waiting for the `LiveToolCallService` lock in `getEntries()`. Another thread was in `LiveToolCallService.setDisplayName`,
  holding that lock and calling its listeners, which were waiting for the `WebActivityRoutes` monitor in
  `toolCallsChanged()`. Three MCP threads were queued in `recordStart`. Fixed by notifying listeners after releasing
  the lock (commit `7d0b1e203`).
- **Platform static.** `com.intellij.util.CharsetDetector$TerminateException.INSTANCE` is a singleton exception that
  does not override `fillInStackTrace()`. It was created while `SearchTextTool` was on the stack, so its backtrace held
  that class and, through it, the class loader. This is a platform bug and is not fixable in the plugin.

## Clean up

Each dump is 1 to 5 GB and IntelliJ writes a new one for every failed unload. Delete the old
`~/unload-*.hprof` files once they have been analysed.
