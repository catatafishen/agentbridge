package com.github.catatafishen.agentbridge.client.acp;

import com.github.catatafishen.agentbridge.services.AgentBridgeService;
import com.intellij.openapi.application.Application;
import com.intellij.openapi.application.ApplicationManager;
import com.intellij.openapi.diagnostic.Logger;
import com.intellij.openapi.util.Disposer;

import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Global registry of all live agent sub-processes.
 *
 * <p>Registers a JVM shutdown hook that kills every tracked process when the JVM exits —
 * including on SIGTERM and {@link System#exit(int)}.  This is a safety net for the case
 * where IntelliJ crashes, is force-closed, or {@link
 * com.github.catatafishen.agentbridge.services.ActiveAgentManager#dispose()} fails
 * to complete before the JVM shuts down.  Without this hook, Kiro/Junie/Claude processes
 * can survive the IDE and keep making API calls unsupervised.
 *
 * <p>The hook is removed when {@link AgentBridgeService} is disposed (plugin unload or IDE exit),
 * after killing the tracked processes. A hook left registered would keep this class, and with it
 * the whole plugin class loader, reachable from the JVM's static hook list, so a dynamic plugin
 * update could never unload the old version.
 *
 * <p>Note: shutdown hooks do <em>not</em> run on SIGKILL — that is unpreventable.
 */
final class ClientProcessRegistry {

    private static final Logger LOG = Logger.getInstance(ClientProcessRegistry.class);
    private static final Set<Process> PROCESSES = ConcurrentHashMap.newKeySet();
    private static final Object HOOK_LOCK = new Object();

    /**
     * The installed shutdown hook, or {@code null} when none is installed. Installed lazily on the
     * first {@link #register}, not in a static initializer: the platform forbids requesting a service
     * (here {@link AgentBridgeService}, the disposal parent) during class initialization.
     */
    private static Thread installedHook;

    private ClientProcessRegistry() {
    }

    static void register(Process process) {
        PROCESSES.add(process);
        ensureShutdownHookInstalled();
    }

    private static void ensureShutdownHookInstalled() {
        synchronized (HOOK_LOCK) {
            if (installedHook != null) {
                return;
            }
            Thread hook = new Thread(ClientProcessRegistry::killAll, "agentbridge-process-cleanup");
            hook.setDaemon(false);
            Runtime.getRuntime().addShutdownHook(hook);
            installedHook = hook;
            Application application = ApplicationManager.getApplication();
            if (application != null) {
                Disposer.register(application.getService(AgentBridgeService.class), () -> {
                    killAll();
                    uninstallShutdownHook(hook);
                });
            }
        }
    }

    private static void uninstallShutdownHook(Thread hook) {
        synchronized (HOOK_LOCK) {
            if (installedHook == hook) {
                installedHook = null;
            }
        }
        removeShutdownHook(hook);
    }

    static void unregister(Process process) {
        if (process != null) {
            PROCESSES.remove(process);
        }
    }

    private static void removeShutdownHook(Thread hook) {
        try {
            Runtime.getRuntime().removeShutdownHook(hook);
        } catch (IllegalStateException e) {
            // The JVM is already shutting down, so the hook runs anyway and is about to be discarded.
            LOG.debug("JVM shutdown in progress; leaving the process cleanup hook in place", e);
        }
    }

    private static void killAll() {
        for (Process p : PROCESSES) {
            if (p != null && p.isAlive()) {
                try {
                    AcpClient.destroyProcessTree(p);
                } catch (Exception ignored) {
                    // Best-effort: we are shutting down, nothing useful we can do here.
                }
            }
        }
    }
}
