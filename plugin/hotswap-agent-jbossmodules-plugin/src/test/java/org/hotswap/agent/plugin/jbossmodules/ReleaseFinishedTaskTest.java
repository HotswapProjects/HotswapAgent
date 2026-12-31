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
package org.hotswap.agent.plugin.jbossmodules;

import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assume.assumeTrue;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.lang.ref.WeakReference;
import java.net.URL;
import java.net.URLClassLoader;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;

import org.hotswap.agent.javassist.ClassPool;
import org.hotswap.agent.javassist.CtClass;
import org.junit.Test;

/**
 * A worker thread of JBoss Threads must not keep the application its first task belonged to.
 */
public class ReleaseFinishedTaskTest {

    // by name, the versions of JBoss Threads with this problem need Java 17 and the tests are also compiled with Java 11
    private static final String EXECUTOR_CLASS = "org.jboss.threads.EnhancedQueueExecutor";
    private static final String TASK_CLASS = EXECUTOR_CLASS + "$Task";

    @Test
    public void workerDoesNotKeepClassLoaderOfFirstTask() throws Exception {
        assumeTrue("JBoss Threads needs Java 17", Runtime.version().feature() >= 17);
        ExecutorService executor = newPatchedExecutor();
        try {
            WeakReference<ClassLoader> application = runTaskOfApplication(executor);
            for (int i = 0; i < 50 && application.get() != null; i++) {
                System.gc();
                Thread.sleep(20);
            }
            assertNull("the class loader of the application is in use", application.get());
        } finally {
            executor.shutdownNow();
        }
    }

    @Test
    public void periodicTaskIsExecutedAgain() throws Exception {
        assumeTrue("JBoss Threads needs Java 17", Runtime.version().feature() >= 17);
        ScheduledExecutorService executor = (ScheduledExecutorService) newPatchedExecutor();
        try {
            CountDownLatch fixedRate = new CountDownLatch(3);
            CountDownLatch fixedDelay = new CountDownLatch(3);
            executor.scheduleAtFixedRate(fixedRate::countDown, 0, 10, TimeUnit.MILLISECONDS);
            executor.scheduleWithFixedDelay(fixedDelay::countDown, 0, 10, TimeUnit.MILLISECONDS);
            assertTrue("fixed rate", fixedRate.await(10, TimeUnit.SECONDS));
            assertTrue("fixed delay", fixedDelay.await(10, TimeUnit.SECONDS));
        } finally {
            executor.shutdownNow();
        }
    }

    // in a method of its own, so that the test does not keep the class loader on its stack
    private static WeakReference<ClassLoader> runTaskOfApplication(ExecutorService executor) throws Exception {
        ClassLoader application = new URLClassLoader(new URL[0], null);
        CountDownLatch finished = new CountDownLatch(1);
        Thread thread = Thread.currentThread();
        ClassLoader old = thread.getContextClassLoader();
        thread.setContextClassLoader(application);
        try {
            executor.execute(finished::countDown);
        } finally {
            thread.setContextClassLoader(old);
        }
        finished.await(10, TimeUnit.SECONDS);
        return new WeakReference<>(application);
    }

    // JBoss Threads in a class loader of its own, with the class the plugin transformed
    private static ExecutorService newPatchedExecutor() throws Exception {
        ClassPool classPool = new ClassPool();
        classPool.appendSystemPath();
        CtClass task = classPool.get(TASK_CLASS);
        JBossModulesPlugin.releaseFinishedTask(task);
        byte[] taskBytes = task.toBytecode();

        ClassLoader parent = ReleaseFinishedTaskTest.class.getClassLoader();
        ClassLoader classLoader = new ClassLoader(parent) {
            @Override
            protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
                if (!name.startsWith("org.jboss.threads.")) {
                    return super.loadClass(name, resolve);
                }
                synchronized (getClassLoadingLock(name)) {
                    Class<?> loaded = findLoadedClass(name);
                    return loaded != null ? loaded : define(name);
                }
            }

            private Class<?> define(String name) throws ClassNotFoundException {
                try (InputStream in = name.equals(TASK_CLASS) ? new ByteArrayInputStream(taskBytes)
                        : parent.getResourceAsStream(name.replace('.', '/') + ".class")) {
                    byte[] bytes = readAll(in);
                    return defineClass(name, bytes, 0, bytes.length);
                } catch (IOException | NullPointerException e) {
                    throw new ClassNotFoundException(name, e);
                }
            }
        };
        Object builder = classLoader.loadClass(EXECUTOR_CLASS + "$Builder").getDeclaredConstructor().newInstance();
        // as the thread factory of JBoss Threads, a new thread would inherit the context class loader of the application
        ThreadFactory threadFactory = runnable -> {
            Thread thread = new Thread(runnable, "worker");
            thread.setContextClassLoader(null);
            return thread;
        };
        builder.getClass().getMethod("setThreadFactory", ThreadFactory.class).invoke(builder, threadFactory);
        builder.getClass().getMethod("setCorePoolSize", int.class).invoke(builder, 1);
        builder.getClass().getMethod("setMaximumPoolSize", int.class).invoke(builder, 1);
        return (ExecutorService) builder.getClass().getMethod("build").invoke(builder);
    }

    private static byte[] readAll(InputStream in) throws IOException {
        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
        byte[] buffer = new byte[8192];
        for (int n; (n = in.read(buffer)) >= 0; ) {
            out.write(buffer, 0, n);
        }
        return out.toByteArray();
    }
}
