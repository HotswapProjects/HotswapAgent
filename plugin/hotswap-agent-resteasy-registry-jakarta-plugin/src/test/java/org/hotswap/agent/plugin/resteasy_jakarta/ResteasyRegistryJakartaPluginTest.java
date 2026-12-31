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
package org.hotswap.agent.plugin.resteasy_jakarta;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotSame;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import org.hotswap.agent.command.Scheduler;
import org.hotswap.agent.javassist.ClassClassPath;
import org.hotswap.agent.javassist.ClassPool;
import org.hotswap.agent.javassist.CtClass;
import org.junit.Test;

import resteasyjakartatest.BeanOfRemovedPathResource;
import resteasyjakartatest.RemovedPathResource;

public class ResteasyRegistryJakartaPluginTest {

    private static final String RESOURCE = RemovedPathResource.class.getName();

    /**
     * Class loader of an application with its own copy of some classes, or without them.
     */
    private static class AppClassLoader extends ClassLoader {
        private final List<String> own;
        private final List<String> missing;

        AppClassLoader(List<String> own, List<String> missing) {
            super(ResteasyRegistryJakartaPluginTest.class.getClassLoader());
            this.own = own;
            this.missing = missing;
        }

        @Override
        protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
            if (missing.contains(name)) {
                throw new ClassNotFoundException(name);
            }
            if (!own.contains(name)) {
                return super.loadClass(name, resolve);
            }
            synchronized (getClassLoadingLock(name)) {
                Class<?> c = findLoadedClass(name);
                if (c == null) {
                    byte[] bytes = bytes(name);
                    c = defineClass(name, bytes, 0, bytes.length);
                }
                return c;
            }
        }

        private byte[] bytes(String name) throws ClassNotFoundException {
            try (InputStream in = getParent().getResourceAsStream(name.replace('.', '/') + ".class")) {
                ByteArrayOutputStream out = new ByteArrayOutputStream();
                byte[] buffer = new byte[4096];
                for (int n = in.read(buffer); n > 0; n = in.read(buffer)) {
                    out.write(buffer, 0, n);
                }
                return out.toByteArray();
            } catch (IOException e) {
                throw new ClassNotFoundException(name, e);
            }
        }
    }

    private static AppClassLoader application(String... own) {
        return new AppClassLoader(Arrays.asList(own), new ArrayList<>());
    }

    /**
     * Calls the plugin instance of the application for the redefined class.
     *
     * @return the number of scheduled commands
     */
    private static int reload(ClassLoader appClassLoader, Class<?> redefined) throws Exception {
        List<Object> commands = new ArrayList<>();
        ResteasyRegistryJakartaPlugin plugin = new ResteasyRegistryJakartaPlugin();
        plugin.appClassLoader = appClassLoader;
        plugin.scheduler = (Scheduler) Proxy.newProxyInstance(Scheduler.class.getClassLoader(),
                new Class<?>[] { Scheduler.class }, (proxy, method, args) -> {
                    commands.add(args[0]);
                    return null;
                });
        ClassPool classPool = new ClassPool();
        classPool.appendClassPath(new ClassClassPath(RemovedPathResource.class));
        CtClass ctClass = classPool.get(redefined.getName());
        plugin.entityReload(redefined.getClassLoader(), ctClass, redefined);
        return commands.size();
    }

    @Test
    public void reloadsResourceOfTheApplication() throws Exception {
        ClassLoader application = application(RESOURCE);
        assertEquals(1, reload(application, application.loadClass(RESOURCE)));
    }

    @Test
    public void reloadsResourceSharedByApplications() throws Exception {
        assertEquals(1, reload(application(), RemovedPathResource.class));
        assertEquals(1, reload(application(BeanOfRemovedPathResource.class.getName()), RemovedPathResource.class));
    }

    @Test
    public void ignoresResourceOfAnotherApplication() throws Exception {
        Class<?> redefined = application(RESOURCE).loadClass(RESOURCE);
        ClassLoader other = new AppClassLoader(new ArrayList<>(), Arrays.asList(RESOURCE));
        assertEquals(0, reload(other, redefined));
    }

    @Test
    public void ignoresResourceOfAnotherApplicationWithTheSameName() throws Exception {
        Class<?> redefined = application(RESOURCE).loadClass(RESOURCE);
        ClassLoader other = application(RESOURCE);
        assertNotSame(redefined, other.loadClass(RESOURCE));
        assertEquals(0, reload(other, redefined));
    }
}
