/*
 * Copyright 2013-2026 the HotswapAgent authors.
 *
 * This file is part of HotswapAgent.
 *
 * HotswapAgent is free software: you can redistribute it and/or modify it
 * under the terms of the GNU General Public License as published by the
 * Free Software Foundation, either version 2 of the License, or (at your
 * option) any later version.
 *
 * HotswapAgent is distributed in the hope that it will be useful, but
 * WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE. See the GNU General
 * Public License for more details.
 *
 * You should have received a copy of the GNU General Public License along
 * with HotswapAgent. If not, see http://www.gnu.org/licenses/.
 */
package org.hotswap.agent.config;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

import javax.management.JMException;
import javax.management.MBeanServer;
import javax.management.MBeanServerFactory;
import javax.management.ObjectName;

import org.hotswap.agent.annotation.Plugin;
import org.hotswap.agent.logging.AgentLogger;
import org.hotswap.agent.reload.ReloadReport;
import org.hotswap.agent.util.Version;

final class HotswapAgentManagement implements HotswapAgentMXBean {
    static final String NAME = "org.hotswap.agent:type=HotswapAgent";
    private static final AgentLogger LOGGER = AgentLogger.getLogger(HotswapAgentManagement.class);
    private final PluginManager manager;

    HotswapAgentManagement(PluginManager manager) {
        this.manager = manager;
    }

    // Creating the platform server here would initialize JUL before JBoss installs its LogManager.
    static boolean register(PluginManager manager) {
        try {
            ObjectName runtime = new ObjectName("java.lang:type=Runtime");
            for (MBeanServer server : MBeanServerFactory.findMBeanServer(null)) {
                if (server.isRegistered(runtime)) {
                    server.registerMBean(new HotswapAgentManagement(manager), new ObjectName(NAME));
                    return true;
                }
            }
            return false;
        } catch (JMException e) {
            LOGGER.warning("Cannot register the HotswapAgent MXBean", e);
            return true;
        }
    }

    @Override
    public String getVersion() {
        return Version.version();
    }

    @Override
    public Map<String, List<String>> getPlugins() {
        Map<String, List<String>> result = new TreeMap<>();
        // Copy each synchronized map separately, without nesting registry and instance locks.
        Map<Class, Map<ClassLoader, Object>> registry = manager.getPluginRegistry().getRegisteredPlugins();
        Map<Class<?>, Map<ClassLoader, Object>> plugins = new HashMap<>();
        synchronized (registry) {
            registry.forEach(plugins::put);
        }
        plugins.forEach((type, instances) -> {
            Plugin plugin = type.getAnnotation(Plugin.class);
            String name = plugin == null ? type.getName() : plugin.name();
            synchronized (instances) {
                for (ClassLoader loader : instances.keySet()) {
                    result.computeIfAbsent(ReloadReport.loaderName(loader), key -> new ArrayList<>()).add(name);
                }
            }
        });
        result.values().forEach(Collections::sort);
        return result;
    }

    @Override
    public Map<String, Map<String, String>> getConfiguration() {
        Map<String, Map<String, String>> result = new TreeMap<>();
        Map<ClassLoader, PluginConfiguration> configurations;
        synchronized (manager.classLoaderConfigurations) {
            configurations = new HashMap<>(manager.classLoaderConfigurations);
        }
        configurations.forEach((loader, config) -> result.put(ReloadReport.loaderName(loader), config.effectiveProperties()));
        return result;
    }

    @Override
    public Map<String, String> getStaticFieldPolicies() {
        return manager.staticFieldPolicyOverrides();
    }

    @Override
    public void setStaticFieldPolicy(String classPattern, String mode) {
        manager.setStaticFieldPolicy(classPattern, mode);
    }

    @Override
    public void clearStaticFieldPolicy(String classPattern) {
        manager.clearStaticFieldPolicy(classPattern);
    }

    @Override
    public ReloadReport getLastReload() {
        return manager.getReloadTracker().getLast();
    }

    @Override
    public long getLastStartedReloadId() {
        return manager.getReloadTracker().getLastStartedReloadId();
    }

    @Override
    public List<ReloadReport> getReloads(long sinceId) {
        return manager.getReloadTracker().getReloads(sinceId);
    }

    @Override
    public boolean isReloadInProgress() {
        return manager.getReloadTracker().isReloading();
    }

    @Override
    public ReloadReport waitForReload(long sinceId, long timeoutMillis) throws InterruptedException {
        return manager.getReloadTracker().waitForReload(sinceId, timeoutMillis);
    }
}
