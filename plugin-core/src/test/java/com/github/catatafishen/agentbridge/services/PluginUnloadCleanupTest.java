package com.github.catatafishen.agentbridge.services;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.lang.reflect.Proxy;
import java.net.URL;
import java.net.URLClassLoader;
import java.sql.Driver;
import java.util.List;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PluginUnloadCleanupTest {

    private static Driver driverDefinedBy(ClassLoader loader) {
        return (Driver) Proxy.newProxyInstance(loader, new Class<?>[]{Driver.class}, (proxy, method, args) -> null);
    }

    @Test
    void selectsOnlyDriversDefinedByThePluginLoader() throws IOException {
        try (URLClassLoader pluginLoader = new URLClassLoader(new URL[0], getClass().getClassLoader())) {
            Driver own = driverDefinedBy(pluginLoader);
            Driver foreign = driverDefinedBy(getClass().getClassLoader());

            List<Driver> selected = PluginUnloadCleanup.driversLoadedBy(Stream.of(foreign, own), pluginLoader);

            assertEquals(List.of(own), selected);
        }
    }

    @Test
    void noRegisteredDriversSelectsNothing() {
        assertTrue(PluginUnloadCleanup.driversLoadedBy(Stream.empty(), getClass().getClassLoader()).isEmpty());
    }
}
