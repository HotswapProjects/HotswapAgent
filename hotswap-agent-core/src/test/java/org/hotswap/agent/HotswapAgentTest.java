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
package org.hotswap.agent;

import org.hotswap.agent.config.PluginManager;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import javax.management.MBeanServer;
import javax.management.MBeanServerFactory;
import javax.management.ObjectName;
import javax.management.openmbean.TabularData;

import java.io.File;
import java.io.FileOutputStream;
import java.lang.management.ManagementFactory;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.jar.Attributes;
import java.util.jar.JarOutputStream;
import java.util.jar.Manifest;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class HotswapAgentTest {

    @Rule
    public TemporaryFolder temporaryFolder = new TemporaryFolder();

    /**
     * The agent can be loaded twice, e.g. by -XX:HotswapAgent=fatjar and -javaagent (#560, #600).
     * Only the first one may initialize, otherwise classes are patched twice (DuplicateMemberException).
     */
    @Test
    public void agentLoadedTwiceInitializesOnce() throws Exception {
        String output = runAgent(Main.class, true);
        assertTrue(output, output.contains("main done"));
        assertEquals(output, 1, count(output, "Loading Hotswap agent"));
        assertEquals(output, 1, count(output, "Hotswap agent is already loaded"));
    }

    @Test
    public void registersOnlyAfterThePlatformServerExists() throws Exception {
        String output = runAgent(ManagementMain.class, false, "-Dhotswapagent.disablePlugin=Spring",
                "-DdisabledPlugins=Hibernate, spring", "-DclassInit.staticFields.changed=app.*");
        assertTrue(output, output.contains("management ready"));
    }

    @Test
    public void versionIsAvailableEvenWithJmxDisabled() throws Exception {
        String output = runAgent(ManagementMain.class, false, "-Dhotswapagent.jmx=false");
        assertTrue(output, output.contains("management ready"));
    }

    private String runAgent(Class<?> main, boolean twice, String... options) throws Exception {
        File agentJar = temporaryFolder.newFile("agent.jar");
        Manifest manifest = new Manifest();
        manifest.getMainAttributes().put(Attributes.Name.MANIFEST_VERSION, "1.0");
        manifest.getMainAttributes().putValue("Premain-Class", HotswapAgent.class.getName());
        try (JarOutputStream jar = new JarOutputStream(new FileOutputStream(agentJar), manifest)) {
            // agent classes are on the class path of the started JVM
        }

        List<String> command = new ArrayList<>();
        command.add(System.getProperty("java.home") + File.separator + "bin" + File.separator + "java");
        for (String arg : ManagementFactory.getRuntimeMXBean().getInputArguments()) {
            if (!arg.startsWith("-javaagent") && !arg.startsWith("-agentlib") && !arg.startsWith("-Xrunjdwp")) {
                command.add(arg);
            }
        }
        command.add("-javaagent:" + agentJar.getAbsolutePath()
                + (main == ManagementMain.class ? "=disablePlugin=Tomcat" : ""));
        if (twice) {
            command.add("-javaagent:" + agentJar.getAbsolutePath());
        }
        // DCEVM 11.0.16 can fail to read cgroup v2 metrics while creating the platform server.
        if (main == ManagementMain.class && "11".equals(System.getProperty("java.specification.version"))
                && "Linux".equals(System.getProperty("os.name"))) {
            command.add("-XX:-UseContainerSupport");
        }
        Collections.addAll(command, options);
        command.add("-cp");
        command.add(System.getProperty("java.class.path"));
        command.add(main.getName());

        File log = temporaryFolder.newFile("agent.log");
        Process process = new ProcessBuilder(command).redirectErrorStream(true).redirectOutput(log).start();
        try {
            assertTrue("JVM did not exit", process.waitFor(60, TimeUnit.SECONDS));
        } finally {
            if (process.isAlive()) {
                process.destroyForcibly();
            }
        }
        String output = new String(Files.readAllBytes(log.toPath()), StandardCharsets.UTF_8);
        assertEquals(output, 0, process.exitValue());
        return output;
    }

    public static class ManagementMain {
        public static void main(String[] args) throws Exception {
            String version = System.getProperty("hotswapagent.version");
            assertTrue(version != null && !version.isEmpty());
            assertTrue(MBeanServerFactory.findMBeanServer(null).isEmpty());
            MBeanServer other = MBeanServerFactory.createMBeanServer();
            ObjectName name = new ObjectName("org.hotswap.agent:type=HotswapAgent");
            MBeanServer platform = ManagementFactory.getPlatformMBeanServer();
            boolean enabled = Boolean.parseBoolean(System.getProperty("hotswapagent.jmx", "true"));
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(enabled ? 10 : 4);
            while (!platform.isRegistered(name) && System.nanoTime() < deadline) {
                Thread.sleep(100);
            }
            assertFalse(other.isRegistered(name));
            assertEquals(enabled, platform.isRegistered(name));
            if (enabled) {
                assertEquals(version, platform.getAttribute(name, "Version"));
                assertTrue(HotswapAgent.isPluginDisabled("tomcat"));
                assertTrue(HotswapAgent.isPluginDisabled("SPRING"));
                TabularData configs = (TabularData) platform.getAttribute(name, "Configuration");
                ClassLoader loader = HotswapAgent.class.getClassLoader();
                String key = loader == null ? "bootstrap"
                        : loader.getClass().getName() + "@" + Integer.toHexString(System.identityHashCode(loader));
                TabularData config = (TabularData) configs.get(new Object[]{key}).get("value");
                assertEquals("Hibernate,Spring,Tomcat", config.get(new Object[]{"disabledPlugins"}).get("value"));
                assertEquals("app.*", config.get(new Object[]{"classInit.staticFields.changed"}).get("value"));
                PluginManager manager = PluginManager.getInstance();
                platform.invoke(name, "setStaticFieldPolicy", new Object[]{"app.Cache", "all"},
                        new String[]{"java.lang.String", "java.lang.String"});
                assertEquals("all", manager.getStaticFieldPolicy(loader, "app.Cache"));
                platform.invoke(name, "clearStaticFieldPolicy", new Object[]{"app.Cache"}, new String[]{"java.lang.String"});
                assertEquals("changed", manager.getStaticFieldPolicy(loader, "app.Cache"));
            }
            System.out.println("management ready");
        }
    }

    private static int count(String text, String part) {
        int result = 0;
        for (int i = text.indexOf(part); i >= 0; i = text.indexOf(part, i + 1)) {
            result++;
        }
        return result;
    }

    public static class Main {
        public static void main(String[] args) {
            System.out.println("main done");
            System.exit(0);
        }
    }
}
