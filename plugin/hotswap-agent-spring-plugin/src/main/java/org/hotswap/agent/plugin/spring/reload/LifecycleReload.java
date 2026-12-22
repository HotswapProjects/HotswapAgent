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
package org.hotswap.agent.plugin.spring.reload;

import org.hotswap.agent.logging.AgentLogger;
import org.hotswap.agent.util.ReflectionHelper;
import org.hotswap.agent.util.spring.util.ClassUtils;
import org.springframework.beans.factory.BeanFactoryUtils;
import org.springframework.beans.factory.config.ConfigurableListableBeanFactory;
import org.springframework.context.Lifecycle;
import org.springframework.context.LifecycleProcessor;
import org.springframework.context.Phased;
import org.springframework.context.SmartLifecycle;
import org.springframework.context.support.DefaultLifecycleProcessor;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.Deque;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Stops the running {@link Lifecycle} beans that a reload destroys, and starts the beans that it creates, as the
 * LifecycleProcessor of the context does at close and refresh. Spring calls stop() and start() only then: a destroyed
 * singleton is not stopped.
 */
class LifecycleReload {
    private static final AgentLogger LOGGER = AgentLogger.getLogger(LifecycleReload.class);

    // AbstractApplicationContext.LIFECYCLE_PROCESSOR_BEAN_NAME
    private static final String LIFECYCLE_PROCESSOR_BEAN_NAME = "lifecycleProcessor";

    private final ConfigurableListableBeanFactory beanFactory;
    // the beans that a reload stopped or created and that do not run yet, a later reload starts them
    private final Set<String> beansToStart = new HashSet<>();
    // the names of the Lifecycle singletons that exist before the reload
    private final Set<String> existingBeans = new HashSet<>();
    private final Set<Class<?>> changedClasses = new HashSet<>();
    // The new isRunning() may read a renamed or uninitialized field of the old instance.
    private final Map<String, Lifecycle> uncertainState = new LinkedHashMap<>();
    // the instances that the reload has asked to stop
    private final Set<Lifecycle> stoppedBeans = Collections.newSetFromMap(new IdentityHashMap<>());
    // the processor the context uses, a reload may create the bean of the bean factory again
    private LifecycleProcessor contextProcessor;
    private StopProcessor stopProcessor;
    private volatile Thread reloadThread;
    // starts the beans at the end of the reload, see createStartThread()
    private Thread startThread;
    private CountDownLatch reloadFinished;

    LifecycleReload(ConfigurableListableBeanFactory beanFactory) {
        this.beanFactory = beanFactory;
    }

    void begin() {
        existingBeans.clear();
        for (String beanName : beanFactory.getSingletonNames()) {
            if (getLifecycleBean(beanName) != null) {
                existingBeans.add(beanName);
            }
        }
        if (contextProcessor == null && beanFactory.containsSingleton(LIFECYCLE_PROCESSOR_BEAN_NAME)) {
            Object processor = beanFactory.getSingleton(LIFECYCLE_PROCESSOR_BEAN_NAME);
            if (processor instanceof LifecycleProcessor) {
                contextProcessor = (LifecycleProcessor) processor;
            }
        }
        reloadThread = Thread.currentThread();
    }

    void classesChanged(Collection<Class<?>> classes) {
        changedClasses.addAll(classes);
    }

    /**
     * Stops the running Lifecycle beans among the given beans and the beans that depend on them, which Spring
     * destroys with them, in the order the context stops them at close.
     */
    void stop(Collection<String> beanNames) {
        if (Thread.currentThread() != reloadThread) {
            return;
        }
        Map<String, Lifecycle> runningBeans = new LinkedHashMap<>();
        Deque<String> namesToCheck = new ArrayDeque<>();
        for (String beanName : beanNames) {
            namesToCheck.add(BeanFactoryUtils.transformedBeanName(beanName));
        }
        Set<String> checkedNames = new HashSet<>();
        while (!namesToCheck.isEmpty()) {
            String beanName = namesToCheck.poll();
            if (!checkedNames.add(beanName)) {
                continue;
            }
            Lifecycle bean = getLifecycleBean(beanName);
            if (bean != null && !stoppedBeans.contains(bean) && isRunning(beanName, bean)) {
                stoppedBeans.add(bean);
                runningBeans.put(beanName, bean);
            }
            namesToCheck.addAll(Arrays.asList(beanFactory.getDependentBeans(beanName)));
        }
        if (runningBeans.isEmpty()) {
            return;
        }
        // the new instances are started, even if these fail to stop
        beansToStart.addAll(runningBeans.keySet());
        LOGGER.debug("Stopping Lifecycle beans {} before they are destroyed", runningBeans.keySet());
        createStartThread();
        try {
            if (stopProcessor == null) {
                stopProcessor = new StopProcessor(beanFactory, contextProcessor);
            }
            stopProcessor.stop(runningBeans);
        } catch (Throwable e) {
            LOGGER.warning("Failed to stop Lifecycle beans {}", e, runningBeans.keySet());
        }
    }

    /**
     * Starts the beans that a reload stopped, and the new SmartLifecycle beans with auto startup when the context
     * runs: from the lowest phase, each after the beans it depends on. A bean that fails to start is started by the
     * next reload. Preserve a stopped bean unless its own class changed or its state could not be read.
     * In those cases use the replacement's auto-start policy.
     */
    void end(boolean completed) {
        reloadThread = null;
        stoppedBeans.clear();
        try {
            // A failed reload may have removed definitions it has not registered again yet.
            // After a completed reload, a future bean with a deleted name has its own startup policy.
            if (completed) {
                beansToStart.removeIf(name -> beanFactory.containsSingleton(name)
                        ? getLifecycleBean(name) == null : !beanFactory.containsBeanDefinition(name));
            }
            if (contextProcessor != null && contextProcessor.isRunning()) {
                for (String beanName : beanFactory.getSingletonNames()) {
                    Lifecycle bean = getLifecycleBean(beanName);
                    Lifecycle previous = uncertainState.get(beanName);
                    if (bean == null || beansToStart.contains(beanName) || previous == bean
                            || (existingBeans.contains(beanName) && previous == null)) {
                        continue;
                    }
                    if (isAutoStartup(beanName, bean)) {
                        if (previous != null) {
                            LOGGER.warning("Starting replacement for SmartLifecycle bean '{}' because its previous "
                                    + "state is uncertain. The old instance may still be running.", beanName);
                        }
                        beansToStart.add(beanName);
                    }
                }
            }
            if (!beansToStart.isEmpty()) {
                createStartThread();
            }
        } catch (Throwable e) {
            LOGGER.error("Failed to find the Lifecycle beans to start", e);
        } finally {
            changedClasses.clear();
            uncertainState.clear();
            if (startThread != null) {
                reloadFinished.countDown();
                // Keep the reload lock until the worker has finished updating beansToStart.
                boolean interrupted = false;
                while (startThread.isAlive()) {
                    try {
                        startThread.join();
                    } catch (InterruptedException e) {
                        interrupted = true;
                    }
                }
                startThread = null;
                if (interrupted) {
                    Thread.currentThread().interrupt();
                }
            }
        }
    }

    /**
     * The reload runs in a daemon thread of the agent. The beans are started in a thread that is not a daemon, as
     * at the refresh of the context: the threads they create in start() are then not daemons either. The thread
     * exists from the first stop() of the reload, so that the JVM does not exit when the last thread of a stopped
     * bean has ended.
     */
    private void createStartThread() {
        if (startThread != null) {
            return;
        }
        CountDownLatch finished = new CountDownLatch(1);
        Thread thread = new Thread(() -> {
            try {
                finished.await();
                start();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }, "HotswapAgent-LifecycleReload");
        thread.setDaemon(false);
        try {
            thread.start();
            reloadFinished = finished;
            startThread = thread;
        } catch (Throwable e) {
            LOGGER.error("Failed to create the thread that starts Lifecycle beans", e);
        }
    }

    private void start() {
        // A retry or a thread created before stop() must also respect a stopped context.
        if (contextProcessor != null && !contextProcessor.isRunning()) {
            return;
        }
        Map<String, Lifecycle> beans = new LinkedHashMap<>();
        for (String beanName : beanFactory.getSingletonNames()) {
            Lifecycle bean = beansToStart.contains(beanName) ? getLifecycleBean(beanName) : null;
            if (bean != null) {
                beans.put(beanName, bean);
            }
        }
        Map<Integer, List<String>> phases = new TreeMap<>();
        for (Map.Entry<String, Lifecycle> entry : beans.entrySet()) {
            phases.computeIfAbsent(getPhase(entry.getValue()), phase -> new ArrayList<>()).add(entry.getKey());
        }
        Set<String> starting = new HashSet<>();
        for (List<String> beanNames : phases.values()) {
            for (String beanName : beanNames) {
                doStart(beans, beanName, starting);
            }
        }
    }

    private boolean doStart(Map<String, Lifecycle> beans, String beanName, Set<String> starting) {
        if (!beansToStart.contains(beanName) || starting.contains(beanName)) {
            // Outside this reload, already started, or a back edge in a dependency cycle.
            return true;
        }
        Lifecycle bean = beans.remove(beanName);
        if (bean == null) {
            // Missing or already failed this time. Leave its dependents pending for the next reload.
            return false;
        }
        starting.add(beanName);
        try {
            for (String dependency : beanFactory.getDependenciesForBean(beanName)) {
                if (!doStart(beans, dependency, starting)) {
                    return false;
                }
            }
            if (!bean.isRunning()) {
                // Starting an earlier phase or a dependency can take long enough for the context to stop.
                if (contextProcessor != null && !contextProcessor.isRunning()) {
                    return false;
                }
                LOGGER.debug("Starting Lifecycle bean '{}'", beanName);
                bean.start();
            }
            beansToStart.remove(beanName);
            return true;
        } catch (Throwable e) {
            LOGGER.error("Failed to start Lifecycle bean '{}'", e, beanName);
            return false;
        } finally {
            starting.remove(beanName);
        }
    }

    private Lifecycle getLifecycleBean(String beanName) {
        // only a created singleton, getSingleton would create the early reference of a bean in creation
        if (!beanFactory.containsSingleton(beanName)) {
            return null;
        }
        Object bean = beanFactory.getSingleton(beanName);
        if (bean instanceof Lifecycle && !(bean instanceof LifecycleProcessor)) {
            return (Lifecycle) bean;
        }
        return null;
    }

    private static int getPhase(Lifecycle bean) {
        try {
            return bean instanceof Phased ? ((Phased) bean).getPhase() : 0;
        } catch (Throwable e) {
            LOGGER.warning("Failed to get the phase of Lifecycle bean {}", e, bean.getClass().getName());
            return 0;
        }
    }

    private boolean isRunning(String beanName, Lifecycle bean) {
        try {
            if (bean.isRunning()) {
                return true;
            }
            if (changedClasses.contains(ClassUtils.getUserClass(bean))) {
                uncertainState.put(beanName, bean);
            }
        } catch (Throwable e) {
            uncertainState.put(beanName, bean);
            LOGGER.warning("Failed to check if Lifecycle bean '{}' is running", e, beanName);
        }
        return false;
    }

    private static boolean isAutoStartup(String beanName, Lifecycle bean) {
        try {
            return bean instanceof SmartLifecycle && ((SmartLifecycle) bean).isAutoStartup();
        } catch (Throwable e) {
            LOGGER.warning("Failed to check if Lifecycle bean '{}' starts automatically", e, beanName);
            return false;
        }
    }

    /**
     * Stops the given beans as DefaultLifecycleProcessor stops all Lifecycle beans at the close of the context:
     * from the highest phase, each after the beans that depend on it, the SmartLifecycle beans of a phase at the
     * same time, waiting for them up to the shutdown timeout of the context.
     */
    private static class StopProcessor extends DefaultLifecycleProcessor {
        private Map<String, Lifecycle> beans = Collections.emptyMap();

        @SuppressWarnings({"rawtypes", "unchecked"})
        StopProcessor(ConfigurableListableBeanFactory beanFactory, LifecycleProcessor contextProcessor) {
            setBeanFactory(beanFactory);
            if (contextProcessor instanceof DefaultLifecycleProcessor) {
                Object timeout = ReflectionHelper.getNoException(contextProcessor, DefaultLifecycleProcessor.class,
                        "timeoutPerShutdownPhase");
                if (timeout instanceof Long) {
                    setTimeoutPerShutdownPhase((Long) timeout);
                }
                // Spring 6.2+
                Object phaseTimeouts = ReflectionHelper.getNoException(contextProcessor,
                        DefaultLifecycleProcessor.class, "timeoutsForShutdownPhases");
                Object ownPhaseTimeouts = ReflectionHelper.getNoException(this, DefaultLifecycleProcessor.class,
                        "timeoutsForShutdownPhases");
                if (phaseTimeouts instanceof Map && ownPhaseTimeouts instanceof Map) {
                    ((Map) ownPhaseTimeouts).putAll((Map) phaseTimeouts);
                }
            }
        }

        void stop(Map<String, Lifecycle> beans) {
            this.beans = beans;
            try {
                stop();
            } finally {
                this.beans = Collections.emptyMap();
            }
        }

        @Override
        protected Map<String, Lifecycle> getLifecycleBeans() {
            Map<String, Lifecycle> result = new LinkedHashMap<>();
            beans.forEach((name, bean) -> result.put(name, bean instanceof SmartLifecycle
                    ? new SmartStop(name, (SmartLifecycle) bean) : bean));
            return result;
        }

        @Override
        protected int getPhase(Lifecycle bean) {
            return LifecycleReload.getPhase(bean);
        }
    }

    // Spring 5 waits for the full phase timeout if stop(callback) throws without invoking the callback.
    private static final class SmartStop implements SmartLifecycle {
        private final String name;
        private final SmartLifecycle bean;

        SmartStop(String name, SmartLifecycle bean) {
            this.name = name;
            this.bean = bean;
        }

        @Override
        public void stop(Runnable callback) {
            // A bean may call back before throwing or from another thread after throwing.
            AtomicBoolean completed = new AtomicBoolean();
            Runnable once = () -> {
                if (completed.compareAndSet(false, true)) {
                    callback.run();
                }
            };
            try {
                bean.stop(once);
            } catch (Throwable e) {
                once.run();
                LOGGER.warning("Failed to stop SmartLifecycle bean '{}'. The old instance may still be running.", e, name);
            }
        }

        @Override
        public int getPhase() {
            return bean.getPhase();
        }

        @Override
        public boolean isAutoStartup() {
            return bean.isAutoStartup();
        }

        @Override
        public boolean isRunning() {
            return bean.isRunning();
        }

        @Override
        public void start() {
            bean.start();
        }

        @Override
        public void stop() {
            bean.stop();
        }
    }
}
