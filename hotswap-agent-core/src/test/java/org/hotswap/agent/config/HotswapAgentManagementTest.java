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

import java.io.File;
import java.lang.reflect.Constructor;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.util.Arrays;
import java.util.Collections;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

import javax.management.MBeanServer;
import javax.management.MBeanServerFactory;
import javax.management.ObjectName;
import javax.management.openmbean.CompositeData;
import javax.management.openmbean.TabularData;

import org.hotswap.agent.logging.AgentLogger;
import org.hotswap.agent.plugin.jvm.ClassInitPlugin;
import org.hotswap.agent.reload.ReloadTracker;
import org.hotswap.agent.util.Version;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import static org.junit.Assert.*;

public class HotswapAgentManagementTest {
    @Rule
    public TemporaryFolder folder = new TemporaryFolder();

    private final MBeanServer server = MBeanServerFactory.newMBeanServer();
    private ObjectName name;
    private PluginManager manager;

    @Before
    public void register() throws Exception {
        Constructor<PluginManager> constructor = PluginManager.class.getDeclaredConstructor();
        constructor.setAccessible(true);
        manager = constructor.newInstance();
        name = new ObjectName("org.hotswap.agent:type=HotswapAgent");
        server.registerMBean(new HotswapAgentManagement(manager), name);
    }

    @Test
    public void reportsUseOnlyOpenTypes() throws Exception {
        assertEquals(Version.version(), server.getAttribute(name, "Version"));
        assertNull(server.getAttribute(name, "LastReload"));
        assertEquals(false, server.getAttribute(name, "ReloadInProgress"));
        assertNull(waitForReload(0, 1));
        ReloadTracker tracker = manager.getReloadTracker();
        tracker.agentRedefinitionStarted();
        assertEquals(true, server.getAttribute(name, "ReloadInProgress"));
        FutureTask<CompositeData> waiting = new FutureTask<>(() -> waitForReload(0, 5000));
        new Thread(waiting).start();
        tracker.agentRedefinitionFinished(Collections.singleton(getClass()), null);
        tracker.staticFields(getClass().getClassLoader(), getClass().getName(), "changed",
                Collections.singleton("A"), Collections.emptyList(), Collections.emptyList());
        tracker.logged(getClass(), AgentLogger.Level.WARNING, "message {}", null, 1);
        assertTrue(tracker.update(tracker.getChangeCount(), true, () -> ""));
        CompositeData report = waiting.get(5, TimeUnit.SECONDS);
        assertEquals(report, server.getAttribute(name, "LastReload"));
        assertEquals("FINISHED", report.get("state"));
        assertEquals(1L, report.get("id"));
        CompositeData clazz = ((CompositeData[]) report.get("classes"))[0];
        assertEquals("AGENT", clazz.get("source"));
        assertEquals("REDEFINED", clazz.get("status"));
        CompositeData fields = (CompositeData) clazz.get("staticFields");
        assertArrayEquals(new String[]{"A"}, (String[]) fields.get("reinitialized"));
        assertEquals("message 1", ((CompositeData[]) report.get("messages"))[0].get("text"));
        assertArrayEquals(new CompositeData[]{report}, history(0));
        assertEquals(0, history(1).length);
        assertNull(waitForReload(1, 1));
    }

    @Test
    public void waitSkipsTheReloadAlreadyInProgressBeforeCompilation() throws Exception {
        ReloadTracker tracker = manager.getReloadTracker();
        assertEquals(0L, server.getAttribute(name, "LastStartedReloadId"));
        tracker.agentRedefinitionStarted();
        long since = (Long) server.getAttribute(name, "LastStartedReloadId");
        assertEquals(1L, since);
        assertNull(server.getAttribute(name, "LastReload"));
        tracker.agentRedefinitionFinished(Collections.singleton(String.class), null);
        assertTrue(tracker.update(tracker.getChangeCount(), true, () -> ""));
        assertNull(waitForReload(since, 1));
        assertEquals(since, server.getAttribute(name, "LastStartedReloadId"));

        tracker.agentRedefinitionStarted();
        tracker.agentRedefinitionFinished(Collections.singleton(Integer.class), null);
        assertTrue(tracker.update(tracker.getChangeCount(), true, () -> ""));
        CompositeData report = waitForReload(since, 1000);
        assertEquals(2L, report.get("id"));
        assertEquals("java.lang.Integer", ((CompositeData[]) report.get("classes"))[0].get("className"));
    }

    private CompositeData waitForReload(long since, long timeout) throws Exception {
        return (CompositeData) server.invoke(name, "waitForReload", new Object[]{since, timeout},
                new String[]{"long", "long"});
    }

    private CompositeData[] history(long since) throws Exception {
        return (CompositeData[]) server.invoke(name, "getReloads", new Object[]{since}, new String[]{"long"});
    }

    @Test
    public void nearerStaticFieldPoliciesWinBeforeParentRules() throws Exception {
        File root = folder.newFolder();
        File app = folder.newFolder();
        Files.write(root.toPath().resolve("hotswap-agent.properties"), Arrays.asList(
                "classInit.staticFields.new=app.Cache,app.Other", "classInit.staticFields.changed=lib.*"));
        Files.write(app.toPath().resolve("hotswap-agent.properties"), Arrays.asList(
                "classInit.staticFields.all=app.Cache", "classInit.staticFields=all"));
        try (URLClassLoader parent = new URLClassLoader(new URL[]{root.toURI().toURL()}, null);
             URLClassLoader child = new URLClassLoader(new URL[]{app.toURI().toURL()}, parent)) {
            PluginConfiguration base = new PluginConfiguration(null, parent, false);
            manager.classLoaderConfigurations.put(parent, base);
            manager.classLoaderConfigurations.put(child, new PluginConfiguration(base, child, false));
            assertEquals("new", manager.getStaticFieldPolicy(parent, "app.Cache"));
            assertEquals("all", manager.getStaticFieldPolicy(child, "app.Cache"));
            assertEquals("changed", manager.getStaticFieldPolicy(parent, "lib.X"));
            assertEquals("all", manager.getStaticFieldPolicy(child, "lib.X"));
        }
    }

    @Test
    public void unmatchedClassesFallBackToParentEvenForTheSameMode() throws Exception {
        File root = folder.newFolder();
        File app = folder.newFolder();
        Files.write(root.toPath().resolve("hotswap-agent.properties"), Arrays.asList(
                "classInit.staticFields=changed", "classInit.staticFields.all=app.Cache,lib.Cache"));
        Files.write(app.toPath().resolve("hotswap-agent.properties"), Arrays.asList(
                "classInit.staticFields.new=app.*", "classInit.staticFields.all=other.Cache"));
        try (URLClassLoader parent = new URLClassLoader(new URL[]{root.toURI().toURL()}, null);
             URLClassLoader child = new URLClassLoader(new URL[]{app.toURI().toURL()}, parent)) {
            PluginConfiguration base = new PluginConfiguration(null, parent, false);
            manager.classLoaderConfigurations.put(child, new PluginConfiguration(base, child, false));
            assertEquals("new", manager.getStaticFieldPolicy(child, "app.Cache"));
            assertEquals("all", manager.getStaticFieldPolicy(child, "lib.Cache"));
            assertEquals("all", manager.getStaticFieldPolicy(child, "other.Cache"));
            assertEquals("changed", manager.getStaticFieldPolicy(child, "lib.Other"));
        }
    }

    @Test
    public void nestedClassLoaderUsesItsOwnFileBeforeTheOneOfItsParent() throws Exception {
        File ear = folder.newFolder();
        File war = folder.newFolder();
        Files.write(ear.toPath().resolve("hotswap-agent.properties"), Arrays.asList(
                "classInit.staticFields=all", "watchResources=ear", "webappDir=ear"));
        Files.write(war.toPath().resolve("hotswap-agent.properties"), Arrays.asList(
                "classInit.staticFields.new=app.State", "webappDir=war"));
        ClassLoader agent = PluginManager.class.getClassLoader();
        manager.classLoaderConfigurations.put(agent, new PluginConfiguration(null, agent, false));
        try (URLClassLoader parent = new URLClassLoader(new URL[]{ear.toURI().toURL()}, agent);
             URLClassLoader child = new URLClassLoader(new URL[]{war.toURI().toURL()}, parent);
             URLClassLoader withoutFile = new URLClassLoader(new URL[0], child)) {
            // the parents are not initialized yet
            manager.initClassLoader(withoutFile);
            assertTrue(manager.classLoaderConfigurations.containsKey(parent));
            assertTrue(manager.classLoaderConfigurations.containsKey(child));
            assertEquals("all", manager.getStaticFieldPolicy(parent, "app.State"));
            for (ClassLoader loader : Arrays.asList(child, withoutFile)) {
                assertEquals("new", manager.getStaticFieldPolicy(loader, "app.State"));
                assertEquals("all", manager.getStaticFieldPolicy(loader, "app.Other"));
                assertEquals("war", manager.getPluginConfiguration(loader).getProperty("webappDir"));
                assertEquals("ear", manager.getPluginConfiguration(loader).getProperty("watchResources"));
            }
            assertTrue(manager.getPluginConfiguration(child).containsPropertyFile());
            assertFalse(manager.getPluginConfiguration(withoutFile).containsPropertyFile());
        }
    }

    @Test
    public void excludedParentClassLoaderIsNotInitialized() throws Exception {
        ClassLoader agent = PluginManager.class.getClassLoader();
        manager.classLoaderConfigurations.put(agent, new PluginConfiguration(null, agent, false));
        manager.getHotswapTransformer().setExcludedClassLoaderPatterns(
                Collections.singletonList(Pattern.compile(".*ExcludedLoader")));
        try (ExcludedLoader parent = new ExcludedLoader(agent);
             URLClassLoader child = new URLClassLoader(new URL[0], parent)) {
            manager.initClassLoader(child);
            assertFalse(manager.classLoaderConfigurations.containsKey(parent));
            assertSame(manager.classLoaderConfigurations.get(agent), manager.getPluginConfiguration(child).parent);
        }
    }

    private static class ExcludedLoader extends URLClassLoader {
        ExcludedLoader(ClassLoader parent) {
            super(new URL[0], parent);
        }
    }

    @Test
    public void staticFieldPolicyOverridesAreGlobalAndReversible() throws Exception {
        Files.write(folder.newFile("hotswap-agent.properties").toPath(), Arrays.asList(
                "classInit.staticFields=changed",
                "classInit.staticFields.all=app.*, other.Cache, app.Cache",
                "classInit.staticFields.new=app.state.*, app.Cache, broken**",
                "classInit.staticFields.changed=app.state.C*"));
        try (URLClassLoader child = new URLClassLoader(new URL[]{folder.getRoot().toURI().toURL()}, null);
             URLClassLoader other = new URLClassLoader(new URL[0], null)) {
            manager.classLoaderConfigurations.put(child, new PluginConfiguration(null, child, false));
            assertEquals("changed", manager.getStaticFieldPolicy(child, "unrelated.A"));
            assertEquals("all", manager.getStaticFieldPolicy(child, "other.Cache"));
            assertEquals("all", manager.getStaticFieldPolicy(child, "app.A"));
            assertEquals("new", manager.getStaticFieldPolicy(child, "app.Cache"));
            assertEquals("new", manager.getStaticFieldPolicy(child, "app.state.A"));
            assertEquals("changed", manager.getStaticFieldPolicy(child, "app.state.Cache$Inner"));
            assertNull(manager.getStaticFieldPolicy(other, "app.Cache"));

            assertTrue(((TabularData) server.getAttribute(name, "StaticFieldPolicies")).isEmpty());
            String[] signature = {"java.lang.String", "java.lang.String"};
            server.invoke(name, "setStaticFieldPolicy", new Object[]{"app.*", "changed"}, signature);
            assertEquals("changed", manager.getStaticFieldPolicy(child, "app.Cache"));
            server.invoke(name, "setStaticFieldPolicy", new Object[]{"app.Cache", "all"}, signature);
            assertEquals("all", manager.getStaticFieldPolicy(other, "app.Cache"));
            TabularData policies = (TabularData) server.getAttribute(name, "StaticFieldPolicies");
            assertEquals(2, policies.size());
            assertEquals("all", policies.get(new Object[]{"app.Cache"}).get("value"));
            assertEquals("changed", policies.get(new Object[]{"app.*"}).get("value"));
            server.invoke(name, "setStaticFieldPolicy", new Object[]{"app.Cache", "new"}, signature);
            assertEquals("new", manager.getStaticFieldPolicy(child, "app.Cache"));
            server.invoke(name, "clearStaticFieldPolicy", new Object[]{"app.Cache"}, new String[]{"java.lang.String"});
            assertEquals("changed", manager.getStaticFieldPolicy(child, "app.Cache"));
            server.invoke(name, "clearStaticFieldPolicy", new Object[]{"app.*"}, new String[]{"java.lang.String"});
            assertTrue(((TabularData) server.getAttribute(name, "StaticFieldPolicies")).isEmpty());
            assertEquals(2, policies.size());
            assertEquals("new", manager.getStaticFieldPolicy(child, "app.Cache"));
            assertNull(manager.getStaticFieldPolicy(other, "app.Cache"));
        }
    }

    @Test
    public void invalidOverridesDoNotReplaceAnExistingPolicy() {
        HotswapAgentMXBean bean = new HotswapAgentManagement(manager);
        bean.setStaticFieldPolicy("app.*", "new");
        for (String pattern : new String[] { null, "", " ", "app..Cache", "app.*.Cache", "app.A,app.B" }) {
            assertThrows(IllegalArgumentException.class, () -> bean.setStaticFieldPolicy(pattern, "all"));
            assertThrows(IllegalArgumentException.class, () -> bean.clearStaticFieldPolicy(pattern));
        }
        assertThrows(IllegalArgumentException.class, () -> bean.setStaticFieldPolicy("app.*", "invalid"));
        assertEquals("new", manager.getStaticFieldPolicy(null, "app.A"));
    }

    @Test
    public void pluginAndConfigurationSnapshotsFollowTheClassLoader() throws Exception {
        Files.write(folder.newFile("hotswap-agent.properties").toPath(),
                Collections.singletonList("classInit.staticFields=changed"));
        try (URLClassLoader parent = new URLClassLoader(new URL[0], null);
             URLClassLoader child = new URLClassLoader(new URL[]{folder.getRoot().toURI().toURL()}, parent)) {
            PluginConfiguration root = new PluginConfiguration(null, parent, false);
            root.properties.setProperty("watchResources", "inherited");
            root.properties.setProperty("classInit.staticFields", "new");
            manager.classLoaderConfigurations.put(child, new PluginConfiguration(root, child, false));
            manager.getPluginRegistry().getRegisteredPlugins().put(ClassInitPlugin.class,
                    Collections.singletonMap(child, new Object()));

            Object[] key = {child.getClass().getName() + "@" + Integer.toHexString(System.identityHashCode(child))};
            TabularData plugins = (TabularData) server.getAttribute(name, "Plugins");
            assertArrayEquals(new String[]{"ClassInitPlugin"}, (String[]) plugins.get(key).get("value"));
            TabularData configurations = (TabularData) server.getAttribute(name, "Configuration");
            TabularData properties = (TabularData) configurations.get(key).get("value");
            assertEquals("inherited", properties.get(new Object[]{"watchResources"}).get("value"));
            assertEquals("changed", properties.get(new Object[]{"classInit.staticFields"}).get("value"));
            assertFalse(properties.containsKey(new Object[]{"java.home"}));
            manager.classLoaderConfigurations.remove(child);
            assertTrue(((TabularData) server.getAttribute(name, "Configuration")).isEmpty());
        }
    }
}
