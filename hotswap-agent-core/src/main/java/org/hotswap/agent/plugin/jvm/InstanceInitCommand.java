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
package org.hotswap.agent.plugin.jvm;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import com.jetbrains.Extensions;
import com.jetbrains.Hotswap;
import com.jetbrains.JBR;
import org.hotswap.agent.command.Command;
import org.hotswap.agent.command.Scheduler;
import org.hotswap.agent.logging.AgentLogger;

/**
 * Calls the method {@value InstanceInitPlugin#INIT_METHOD}, added by {@link InstanceInitPlugin}, on the existing
 * instances JBR updated to the new layout of a class declaring the method.
 * <p>
 * The JBR listener only takes the instances, see {@link #take(Scheduler)}: it runs in the thread which
 * finished the redefinition, e.g. the JDWP thread of a debugger, and the initializers may wait for other threads. The
 * command runs them after the static initializers scheduled by {@link ClassInitPlugin}, superclass first.
 *
 * @author Vladimir Dvorak
 */
public final class InstanceInitCommand implements Command {

    private static final AgentLogger LOGGER = AgentLogger.getLogger(InstanceInitCommand.class);

    // how long the command waits for the static initializers
    static final long CLASS_INIT_TIMEOUT = 10000;

    private static final InstanceInitCommand INSTANCE = new InstanceInitCommand();

    // instances taken from JBR and not initialized yet, one map per redefinition
    private static final List<Map<Class<?>, Object[]>> PENDING = new ArrayList<>();

    // the command is initializing the instances taken from PENDING
    private static boolean running;

    // the service providing the instances, null if not resolved yet
    private static Hotswap hotswap;

    // the JBR does not provide the instances
    private static boolean unsupported;

    private InstanceInitCommand() {
    }

    /**
     * Take the instances JBR collected in the redefinition which has just finished and schedule their initialization.
     * Called by the JBR listener, before the scheduler is told the redefinition finished.
     */
    public static void take(Scheduler scheduler) {
        Hotswap service = service();
        if (service == null) {
            return;
        }
        Map<Class<?>, Object[]> instances;
        try {
            instances = service.takeInstancesToInitialize();
        } catch (RuntimeException | LinkageError e) {
            LOGGER.error("Unable to take the instances to initialize from JBR.", e);
            return;
        }
        if (instances == null || instances.isEmpty()) {
            return;
        }
        synchronized (PENDING) {
            PENDING.add(instances);
        }
        scheduler.scheduleCommandOnClassesRedefinedOrTimeout(INSTANCE, 0);
    }

    private static synchronized Hotswap service() {
        if (hotswap == null && !unsupported) {
            try {
                if (JBR.isExtensionSupported(Extensions.HOTSWAP_INSTANCE_INIT)) {
                    hotswap = JBR.getHotswap(Extensions.HOTSWAP_INSTANCE_INIT);
                }
            } catch (RuntimeException | LinkageError e) {
                LOGGER.debug("JBR extension {} not available.", e, Extensions.HOTSWAP_INSTANCE_INIT);
            }
            if (hotswap == null) {
                // an older JBR
                unsupported = true;
                LOGGER.debug("JBR does not report the instances to initialize, new instance fields are initialized "
                        + "by constants only.");
            }
        }
        return hotswap;
    }

    /**
     * @return true if some instances taken from JBR are not initialized yet
     */
    public static boolean isPending() {
        synchronized (PENDING) {
            return running || !PENDING.isEmpty();
        }
    }

    @Override
    public void executeCommand() {
        waitForClassInit();
        List<Map<Class<?>, Object[]>> batches;
        synchronized (PENDING) {
            batches = new ArrayList<>(PENDING);
            PENDING.clear();
            running = true;
        }
        try {
            initialize(batches);
        } finally {
            synchronized (PENDING) {
                running = false;
            }
        }
    }

    private static void waitForClassInit() {
        long end = System.currentTimeMillis() + CLASS_INIT_TIMEOUT;
        while (ClassInitPlugin.hasScheduledCommands()) {
            if (System.currentTimeMillis() > end) {
                LOGGER.debug("Static initializers not finished in {}ms, new instance fields are initialized anyway.",
                        CLASS_INIT_TIMEOUT);
                return;
            }
            try {
                Thread.sleep(10);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
        }
    }

    /**
     * Call {@value InstanceInitPlugin#INIT_METHOD} of each class on its instances. An instance of a subclass is listed
     * for each of its classes declaring the method, the method of the superclass is called first.
     * <p>
     * An instance updated by several redefinitions of a class before the command runs is listed in several batches.
     * The method of the last version of the class is called on it once.
     *
     * @param batches the instances taken from JBR, one map per redefinition
     */
    static void initialize(List<Map<Class<?>, Object[]>> batches) {
        Map<Class<?>, Set<Object>> merged = new LinkedHashMap<>();
        for (Map<Class<?>, Object[]> instances : batches) {
            for (Map.Entry<Class<?>, Object[]> entry : instances.entrySet()) {
                Collections.addAll(merged.computeIfAbsent(entry.getKey(),
                        k -> Collections.newSetFromMap(new IdentityHashMap<>())), entry.getValue());
            }
        }
        List<Map.Entry<Class<?>, Set<Object>>> entries = new ArrayList<>(merged.entrySet());
        entries.sort(Comparator.comparingInt(e -> depth(e.getKey())));
        for (Map.Entry<Class<?>, Set<Object>> entry : entries) {
            initialize(entry.getKey(), entry.getValue());
        }
    }

    private static void initialize(Class<?> clazz, Set<Object> instances) {
        MethodHandle method;
        try {
            method = initMethod(clazz);
        } catch (NoSuchMethodException e) {
            // redefined again meanwhile
            LOGGER.debug("Class {} does not declare " + InstanceInitPlugin.INIT_METHOD
                    + " any more, its new instance fields are not initialized.", clazz.getName());
            return;
        } catch (ReflectiveOperationException | RuntimeException | LinkageError e) {
            // the other classes are initialized
            LOGGER.error("Unable to access " + InstanceInitPlugin.INIT_METHOD + " of class {}.", e, clazz.getName());
            return;
        }
        int failed = 0;
        for (Object instance : instances) {
            try {
                method.invoke(instance);
            } catch (Throwable e) {
                if (failed++ == 0) {
                    LOGGER.error("Initializing new fields of an instance of class {} failed.", e, clazz.getName());
                } else {
                    LOGGER.debug("Initializing new fields of an instance of class {} failed.", e, clazz.getName());
                }
            }
        }
        LOGGER.debug("New fields of {} instances of class {} initialized, {} failed.", instances.size(),
                clazz.getName(), failed);
    }

    /**
     * Find the method by a lookup in the class, which resolves the types of this method only. {@link
     * Class#getDeclaredMethod} resolves the types of all methods of the class and fails if one of them is missing, e.g.
     * an optional dependency.
     */
    private static MethodHandle initMethod(Class<?> clazz) throws ReflectiveOperationException {
        MethodHandles.Lookup lookup = MethodHandles.privateLookupIn(clazz, MethodHandles.lookup());
        return lookup.findSpecial(clazz, InstanceInitPlugin.INIT_METHOD, MethodType.methodType(void.class), clazz);
    }

    private static int depth(Class<?> clazz) {
        int depth = 0;
        for (Class<?> c = clazz.getSuperclass(); c != null; c = c.getSuperclass()) {
            depth++;
        }
        return depth;
    }

    @Override
    public String toString() {
        return "InstanceInitCommand";
    }
}
