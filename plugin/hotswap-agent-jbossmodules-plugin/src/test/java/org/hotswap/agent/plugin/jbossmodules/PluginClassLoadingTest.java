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

import org.hotswap.agent.config.PluginManager;
import org.hotswap.agent.javassist.ClassPool;
import org.hotswap.agent.javassist.CtClass;
import org.hotswap.agent.plugin.cdi.HaCdiCommons;
import org.hotswap.agent.util.classloader.ClassLoaderDefineClassPatcher;
import org.jboss.modules.ConcurrentClassLoader;
import org.jboss.modules.ModuleFinder;
import org.jboss.modules.ModuleLoader;
import org.jboss.modules.ModuleSpec;
import org.junit.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

public class PluginClassLoadingTest {
    private static class OtherLoader extends ConcurrentClassLoader {
        static {
            registerAsParallelCapable();
        }
    }

    private final ModuleLoader modules = new ModuleLoader(new ModuleFinder[] { new ModuleFinder() {
        @Override
        public ModuleSpec findModule(String name, ModuleLoader delegateLoader) {
            return ModuleSpec.build(name).create();
        }
    }});

    @Test
    public void unrelatedConcurrentLoadersKeepEagerPatching() {
        ClassLoader other = new OtherLoader();
        assertTrue(new ClassLoaderDefineClassPatcher().isPatchAvailable(other));
    }

    @Test
    public void missingHookDoesNotAdvertiseOnDemandLoading() throws Exception {
        ClassPool pool = new ClassPool(true);
        CtClass unknown = pool.makeClass("test.UnknownLoader");
        ModuleClassLoaderTransformer.patchConcurrentClassLoader(pool, unknown);
        assertFalse(unknown.subtypeOf(pool.get(ClassLoaderDefineClassPatcher.OnDemand.class.getName())));
    }

    @Test
    public void initializationDoesNotDefineUnusedPlugins() throws Exception {
        ClassLoader loader = modules.loadModule("test").getClassLoader();
        PluginManager manager = PluginManager.getInstance();
        manager.initClassLoader(loader);
        for (Class<?> type : manager.getInstrumentation().getAllLoadedClasses()) {
            if (type.getClassLoader() == loader && type.getName().startsWith(PluginManager.PLUGIN_PACKAGE + ".")) {
                fail("Unexpected plugin class " + type);
            }
        }
        assertSame(PluginManager.class, loader.loadClass(PluginManager.class.getName()));
        assertSame(loader, loader.loadClass(MapOrDefault.class.getName()).getClassLoader());
    }

    @Test
    public void firstLookupBeforeInitializationBindsToTheModule() throws Exception {
        ClassLoader first = modules.loadModule("first").getClassLoader();
        ClassLoader second = modules.loadModule("second").getClassLoader();
        String name = MapOrDefault.class.getName();
        Class<?> local = Class.forName(name, false, first);
        assertSame(first, local.getClassLoader());
        PluginManager.getInstance().initClassLoader(first);
        assertSame(local, first.loadClass(name));
        assertSame(second, second.loadClass(name).getClassLoader());
    }

    private @interface TestScope {}

    @Test
    public void weldAndEjbReloadSeeScopeRegisteredDuringWarRequest() throws Exception {
        ClassLoader war = modules.loadModule("deployment.app.ear.web.war").getClassLoader();
        ClassLoader ejb = modules.loadModule("deployment.app.ear.beans.jar").getClassLoader();
        ClassLoader weld = modules.loadModule("org.jboss.weld.core").getClassLoader();
        Thread thread = Thread.currentThread();
        ClassLoader original = thread.getContextClassLoader();
        try {
            thread.setContextClassLoader(war);
            Class<?> helper = weld.loadClass(HaCdiCommons.class.getName());
            assertSame(weld, helper.getClassLoader());
            helper.getMethod("registerContextClass", Class.class, Class.class)
                    .invoke(null, TestScope.class, String.class);

            thread.setContextClassLoader(weld);
            assertTrue((Boolean) helper.getMethod("isRegisteredScope", Class.class).invoke(null, TestScope.class));
            thread.setContextClassLoader(ejb);
            assertSame(String.class, HaCdiCommons.getContextClass(TestScope.class));
        } finally {
            thread.setContextClassLoader(original);
        }
    }

    @Test
    public void concurrentLookupsShareOneLocalDefinition() throws Exception {
        ClassLoader loader = modules.loadModule("concurrent").getClassLoader();
        int threads = 4;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CyclicBarrier start = new CyclicBarrier(threads);
        try {
            List<Future<Class<?>>> results = new ArrayList<>();
            for (int i = 0; i < threads; i++) {
                results.add(pool.submit(() -> {
                    start.await();
                    return loader.loadClass(MapOrDefault.class.getName());
                }));
            }
            Class<?> local = results.get(0).get(10, TimeUnit.SECONDS);
            assertSame(loader, local.getClassLoader());
            for (Future<Class<?>> result : results) {
                assertSame(local, result.get(10, TimeUnit.SECONDS));
            }
        } finally {
            pool.shutdownNow();
        }
    }
}
