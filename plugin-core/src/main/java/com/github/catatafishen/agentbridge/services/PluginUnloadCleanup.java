package com.github.catatafishen.agentbridge.services;

import com.intellij.ide.plugins.DynamicPluginListener;
import com.intellij.ide.plugins.IdeaPluginDescriptor;
import com.intellij.openapi.diagnostic.Logger;
import com.intellij.openapi.project.Project;
import com.intellij.openapi.project.ProjectManager;
import org.jetbrains.annotations.NotNull;

import java.sql.Driver;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.List;
import java.util.stream.Stream;

/**
 * Releases what would otherwise keep the old plugin class loader alive after a dynamic plugin unload or update,
 * which makes the update fail with "plugin didn't unload fully" and forces an IDE restart.
 *
 * <ul>
 *   <li>Stops each open project's agent and MCP server while every plugin service is still registered. The
 *       platform unregisters a plugin's services before disposing them, so the same work done from
 *       {@code dispose()} looks up services that are gone, and each failed lookup is cached in the project's
 *       service container under the plugin's class.</li>
 *   <li>Deregisters the JDBC drivers this plugin loaded (the bundled SQLite driver). Loading it registers it in
 *       {@link DriverManager}'s JVM-wide list, which otherwise keeps the driver class reachable.</li>
 * </ul>
 *
 * <p>Declared as an application listener in {@code plugin.xml}, so it runs even if nothing created it before.
 */
public final class PluginUnloadCleanup implements DynamicPluginListener {

    private static final Logger LOG = Logger.getInstance(PluginUnloadCleanup.class);

    @Override
    public void beforePluginUnload(@NotNull IdeaPluginDescriptor pluginDescriptor, boolean isUpdate) {
        ClassLoader ownLoader = PluginUnloadCleanup.class.getClassLoader();
        if (pluginDescriptor.getPluginClassLoader() != ownLoader) return;
        for (Project project : ProjectManager.getInstance().getOpenProjects()) {
            shutDownProjectServices(project);
        }
        deregisterJdbcDrivers(ownLoader);
    }

    private static void shutDownProjectServices(@NotNull Project project) {
        if (project.isDisposed()) return;
        try {
            ActiveAgentManager agentManager = project.getServiceIfCreated(ActiveAgentManager.class);
            if (agentManager != null) agentManager.shutdown();
            McpServerControl mcpServer = project.getServiceIfCreated(McpServerControl.class);
            if (mcpServer != null && mcpServer.isRunning()) mcpServer.stop();
        } catch (RuntimeException e) {
            LOG.warn("Could not stop the agent and MCP server of " + project.getName()
                + " before unloading; the plugin may not unload fully", e);
        }
    }

    private static void deregisterJdbcDrivers(@NotNull ClassLoader ownLoader) {
        for (Driver driver : driversLoadedBy(DriverManager.drivers(), ownLoader)) {
            try {
                DriverManager.deregisterDriver(driver);
            } catch (SQLException e) {
                LOG.warn("Could not deregister JDBC driver " + driver.getClass().getName()
                    + "; the plugin may not unload fully", e);
            }
        }
    }

    /**
     * Returns the drivers whose class was defined by {@code loader}. Drivers from other plugins or the
     * platform are left alone.
     */
    static @NotNull List<Driver> driversLoadedBy(@NotNull Stream<Driver> drivers, @NotNull ClassLoader loader) {
        return drivers.filter(d -> d.getClass().getClassLoader() == loader).toList();
    }
}
