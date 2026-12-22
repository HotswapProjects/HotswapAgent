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

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.springframework.beans.factory.support.DefaultListableBeanFactory;
import org.springframework.context.SmartLifecycle;
import org.springframework.context.support.GenericApplicationContext;

import java.util.Collections;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class LifecycleReloadTest {
    private final GenericApplicationContext context = new GenericApplicationContext();
    private final DefaultListableBeanFactory factory = context.getDefaultListableBeanFactory();
    private final LifecycleReload reload = new LifecycleReload(factory);

    @Before
    public void refresh() {
        context.refresh();
    }

    @After
    public void close() {
        context.close();
    }

    @Test
    public void stoppingContextDuringDependencyStartupPreventsFurtherStarts() {
        reload.begin();
        Worker dependent = register("dependent");
        Worker dependency = new Worker() {
            @Override
            public void start() {
                super.start();
                context.stop();
            }
        };
        factory.registerSingleton("dependency", dependency);
        factory.registerDependentBean("dependency", "dependent");
        reload.end(true);

        assertEquals(1, dependency.attempts);
        assertFalse(context.isRunning());
        assertEquals(0, dependent.attempts);
    }

    @Test
    public void interruptedReloadWaitsForStartupAndRestoresInterruptStatus() throws Exception {
        CountDownLatch starting = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        AtomicBoolean interrupted = new AtomicBoolean();
        Worker worker = new Worker() {
            @Override
            public void start() {
                starting.countDown();
                try {
                    if (!release.await(5, TimeUnit.SECONDS)) {
                        throw new IllegalStateException("Timed out waiting to finish startup");
                    }
                } catch (InterruptedException e) {
                    throw new IllegalStateException(e);
                }
                super.start();
            }
        };
        Thread thread = new Thread(() -> {
            reload.begin();
            factory.registerSingleton("worker", worker);
            reload.end(true);
            interrupted.set(Thread.currentThread().isInterrupted());
        });
        thread.start();
        try {
            assertTrue(starting.await(5, TimeUnit.SECONDS));
            thread.interrupt();
            thread.join(250);
            assertTrue("Reload returned while start() was blocked", thread.isAlive());
        } finally {
            release.countDown();
            thread.join(5000);
        }
        assertFalse(thread.isAlive());
        assertTrue(interrupted.get());
        assertTrue(worker.isRunning());
    }

    @Test
    public void failedDependencyDefersItsDependentsUntilTheNextReload() {
        reload.begin();
        Worker downstream = register("downstream");
        Worker dependent = register("dependent");
        Worker dependency = register("dependency");
        dependency.fail = true;
        Worker independent = register("independent");
        factory.registerDependentBean("dependency", "dependent");
        factory.registerDependentBean("dependent", "downstream");
        reload.end(true);

        assertEquals(1, dependency.attempts);
        assertEquals(0, dependent.attempts);
        assertEquals(0, downstream.attempts);
        assertTrue(independent.isRunning());

        dependency.fail = false;
        reload.begin();
        reload.end(true);
        assertTrue(dependency.isRunning());
        assertTrue(dependent.isRunning());
        assertTrue(downstream.isRunning());
        assertEquals(1, independent.attempts);
    }

    @Test
    public void circularDependenciesStartOnce() {
        reload.begin();
        Worker first = register("first");
        Worker second = register("second");
        factory.registerDependentBean("first", "second");
        factory.registerDependentBean("second", "first");
        reload.end(true);
        assertEquals(1, first.attempts);
        assertEquals(1, second.attempts);
    }

    @Test
    public void removedBeanDoesNotStartANewBeanWithTheSameName() {
        removeRunningWorker(true);
        reload.begin();
        Worker replacement = register("worker");
        replacement.autoStartup = false;
        reload.end(true);
        assertFalse(replacement.isRunning());
    }

    @Test
    public void replacementWithoutLifecycleDoesNotBlockItsDependents() {
        Worker worker = register("worker");
        worker.start();
        reload.begin();
        reload.stop(Collections.singleton("worker"));
        factory.destroySingleton("worker");
        factory.registerSingleton("worker", new Object());
        Worker dependent = register("dependent");
        factory.registerDependentBean("worker", "dependent");
        reload.end(true);
        assertTrue(dependent.isRunning());
    }

    @Test
    public void failedReloadKeepsThePendingRestart() {
        removeRunningWorker(false);
        reload.begin();
        Worker replacement = register("worker");
        replacement.autoStartup = false;
        reload.end(true);
        assertTrue(replacement.isRunning());
    }

    @Test
    public void unreadableStateUsesAutoStartupOfReplacement() {
        Worker original = register("worker");
        original.start();
        reload.begin();
        original.unreadable = true;
        reload.stop(Collections.singleton("worker"));
        factory.destroySingleton("worker");
        Worker replacement = register("worker");
        reload.end(true);
        assertTrue(replacement.isRunning());
    }

    @Test
    public void changedClassRespectsDisabledAutoStartup() {
        register("worker");
        reload.begin();
        reload.classesChanged(Collections.singleton(Worker.class));
        reload.stop(Collections.singleton("worker"));
        factory.destroySingleton("worker");
        Worker replacement = register("worker");
        replacement.autoStartup = false;
        reload.end(true);
        assertFalse(replacement.isRunning());
    }

    private void removeRunningWorker(boolean completed) {
        Worker worker = register("worker");
        worker.start();
        reload.begin();
        reload.stop(Collections.singleton("worker"));
        factory.destroySingleton("worker");
        reload.end(completed);
        assertFalse(worker.isRunning());
    }

    private Worker register(String name) {
        Worker worker = new Worker();
        factory.registerSingleton(name, worker);
        return worker;
    }

    private static class Worker implements SmartLifecycle {
        boolean autoStartup = true;
        boolean fail;
        boolean unreadable;
        boolean running;
        int attempts;

        @Override
        public void start() {
            attempts++;
            if (fail) {
                throw new IllegalStateException("Cannot start");
            }
            running = true;
        }

        @Override
        public void stop() {
            running = false;
        }

        @Override
        public boolean isRunning() {
            if (unreadable) {
                throw new IllegalStateException("Cannot read state");
            }
            return running;
        }

        @Override
        public boolean isAutoStartup() {
            return autoStartup;
        }
    }
}
