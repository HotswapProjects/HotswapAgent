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
package org.hotswap.agent.plugin.jvm.classinit;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.lang.management.ManagementFactory;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;
import java.util.jar.Attributes;
import java.util.jar.JarOutputStream;
import java.util.jar.Manifest;

import org.hotswap.agent.HotswapAgent;
import org.hotswap.agent.config.PluginManager;

/**
 * Loads HotswapAgent into the running JVM.
 * <p>
 * The tests of hotswap-agent-core run before the jar of the agent is built, so they cannot be started with -javaagent.
 * The jar loaded here has a manifest only, the agent itself is on the class path. It is loaded from another process:
 * a JVM must not attach to itself unless it is started with -Djdk.attach.allowAttachSelf.
 */
public class AgentAttacher {

    public static synchronized void attach() throws Exception {
        if (PluginManager.getInstance().getInstrumentation() != null) {
            return;
        }
        File jar = agentJar();
        try {
            String javaHome = System.getProperty("java.home");
            String classPath = System.getProperty("java.class.path");
            File toolsJar = new File(javaHome, "../lib/tools.jar"); // Java 8
            if (toolsJar.exists()) {
                classPath += File.pathSeparator + toolsJar.getPath();
            }
            String runtimeName = ManagementFactory.getRuntimeMXBean().getName();

            List<String> command = new ArrayList<>();
            command.add(new File(javaHome, "bin/java").getPath());
            command.add("-cp");
            command.add(classPath);
            command.add(AgentAttacher.class.getName());
            command.add(runtimeName.substring(0, runtimeName.indexOf('@')));
            command.add(jar.getAbsolutePath());
            Process process = new ProcessBuilder(command).inheritIO().start();
            if (process.waitFor() != 0) {
                throw new IllegalStateException("Unable to load HotswapAgent, exit code " + process.exitValue());
            }
        } finally {
            jar.delete();
        }
        if (PluginManager.getInstance().getInstrumentation() == null) {
            throw new IllegalStateException("HotswapAgent is loaded by another class loader");
        }
    }

    private static File agentJar() throws IOException {
        Manifest manifest = new Manifest();
        Attributes attributes = manifest.getMainAttributes();
        attributes.put(Attributes.Name.MANIFEST_VERSION, "1.0");
        attributes.putValue("Agent-Class", HotswapAgent.class.getName());
        attributes.putValue("Can-Redefine-Classes", "true");
        attributes.putValue("Can-Retransform-Classes", "true");
        File jar = Files.createTempFile("hotswap-agent-test", ".jar").toFile();
        new JarOutputStream(new FileOutputStream(jar), manifest).close();
        return jar;
    }

    /**
     * Runs in the other process.
     */
    public static void main(String[] args) throws Exception {
        // com.sun.tools.attach is not on the compile class path of Java 8
        Class<?> virtualMachine = Class.forName("com.sun.tools.attach.VirtualMachine");
        Object vm = virtualMachine.getMethod("attach", String.class).invoke(null, args[0]);
        Method loadAgent = virtualMachine.getMethod("loadAgent", String.class);
        loadAgent.invoke(vm, args[1]);
        virtualMachine.getMethod("detach").invoke(vm);
    }
}
