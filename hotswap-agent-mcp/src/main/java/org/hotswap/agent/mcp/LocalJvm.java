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
package org.hotswap.agent.mcp;

import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;

import com.sun.tools.attach.AttachNotSupportedException;
import com.sun.tools.attach.VirtualMachine;
import com.sun.tools.attach.VirtualMachineDescriptor;

/**
 * A local JVM running HotswapAgent, found with the Attach API.
 *
 * @param mainClass        main class or jar, without the arguments, which can contain secrets
 * @param workingDirectory tells the projects apart
 */
record LocalJvm(long pid, String mainClass, String workingDirectory, String agentVersion) {

    private static final long ATTACH_TIMEOUT_MILLIS = 5000;

    // The attach to a JVM which hangs lasts longer than the timeout. The calls made meanwhile do not start another one.
    private static final Map<String, Attach> PENDING = new ConcurrentHashMap<>();

    /**
     * @param end    when the attach is really over
     * @param answer the same result, or UNRESPONSIVE after the timeout. A later result does not change it.
     */
    private record Attach(CompletableFuture<Answer> end, CompletableFuture<Answer> answer) {
        static Attach start(VirtualMachineDescriptor descriptor) {
            CompletableFuture<Answer> end = CompletableFuture.supplyAsync(() -> find(descriptor), Agents.EXECUTOR);
            return new Attach(end, end.copy().completeOnTimeout(UNRESPONSIVE, ATTACH_TIMEOUT_MILLIS, TimeUnit.MILLISECONDS));
        }
    }

    /** @param jvm null if the JVM could not be inspected or does not run HotswapAgent */
    private record Answer(LocalJvm jvm, boolean responded) {
    }

    private static final Answer UNRESPONSIVE = new Answer(null, false);

    /**
     * @param jvms         the JVMs of this user which run HotswapAgent
     * @param unresponsive pids of live JVMs which could not be inspected, they may run it too
     */
    record Found(List<LocalJvm> jvms, List<Long> unresponsive) {
    }

    static Found list() {
        String self = String.valueOf(ProcessHandle.current().pid());
        return inspect(VirtualMachine.list().stream().filter(vm -> !vm.id().equals(self)).toList());
    }

    static Found inspect(List<VirtualMachineDescriptor> descriptors) {
        Map<String, Attach> attaches = new LinkedHashMap<>();
        for (VirtualMachineDescriptor descriptor : descriptors) {
            String pid = descriptor.id();
            Attach attach = PENDING.computeIfAbsent(pid, key -> Attach.start(descriptor));
            attach.end().whenComplete((answer, e) -> PENDING.remove(pid, attach));
            attaches.put(pid, attach);
        }
        List<LocalJvm> jvms = new ArrayList<>();
        List<Long> unresponsive = new ArrayList<>();
        attaches.forEach((pid, attach) -> {
            Answer answer = attach.answer().join();
            if (!answer.responded()) {
                // A failed attach can also mean the process exited between listing and attaching.
                try {
                    ProcessHandle.of(Long.parseLong(pid)).filter(ProcessHandle::isAlive)
                            .ifPresent(process -> unresponsive.add(process.pid()));
                } catch (NumberFormatException ignored) {
                    // An AttachProvider can use an identifier other than a local pid.
                }
            } else if (answer.jvm() != null) {
                jvms.add(answer.jvm());
            }
        });
        return new Found(jvms, unresponsive);
    }

    private static Answer find(VirtualMachineDescriptor descriptor) {
        try {
            VirtualMachine vm = VirtualMachine.attach(descriptor);
            try {
                Properties properties = vm.getSystemProperties();
                String version = properties.getProperty("hotswapagent.version");
                LocalJvm jvm = version == null ? null : new LocalJvm(Long.parseLong(descriptor.id()),
                        descriptor.displayName().split(" ", 2)[0], properties.getProperty("user.dir"), version);
                return new Answer(jvm, true);
            } finally {
                vm.detach();
            }
        } catch (AttachNotSupportedException | IOException | RuntimeException e) {
            return UNRESPONSIVE;
        }
    }

    static void checkLogManager(String pid, Properties properties) throws ToolException {
        // Starting JMX initializes java.util.logging. A debugger can pause JBoss startup indefinitely.
        if (properties.getProperty("java.class.path", "").contains("jboss-modules")
                && properties.getProperty("java.util.logging.manager", "").isBlank()) {
            throw new ToolException("JVM " + pid + " uses jboss-modules. Wait until java.util.logging.manager is set"
                    + " before starting local JMX, or connect with --jmx-url");
        }
    }

    /**
     * Start the management agent of the JVM unless it runs. It listens only to local connections.
     *
     * @return the JMX service URL
     */
    static String startManagementAgent(String pid) throws ToolException {
        try {
            VirtualMachine vm = VirtualMachine.attach(pid);
            try {
                Properties properties = vm.getSystemProperties();
                if (properties.getProperty("hotswapagent.version") == null) {
                    throw new ToolException("JVM " + pid + " does not run HotswapAgent 2.0.5 or newer");
                }
                if (!Boolean.parseBoolean(properties.getProperty("hotswapagent.jmx", "true"))) {
                    throw new ToolException("JVM " + pid + " runs with -Dhotswapagent.jmx=false, remove the option");
                }
                checkLogManager(pid, properties);
                return vm.startLocalManagementAgent();
            } finally {
                vm.detach();
            }
        } catch (AttachNotSupportedException | IOException e) {
            throw new ToolException("Cannot attach to JVM " + pid, e);
        }
    }
}
