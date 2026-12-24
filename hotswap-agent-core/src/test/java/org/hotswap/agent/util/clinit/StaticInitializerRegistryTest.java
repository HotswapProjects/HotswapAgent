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
package org.hotswap.agent.util.clinit;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.InputStream;
import java.lang.ref.WeakReference;
import java.net.URL;
import java.net.URLClassLoader;
import java.security.CodeSource;
import java.security.ProtectionDomain;
import java.security.cert.Certificate;

import org.hotswap.agent.javassist.bytecode.ClassFile;
import org.hotswap.agent.util.clinit.StaticInitializerRegistry.Change;
import org.junit.Test;

public class StaticInitializerRegistryTest {

    public static class V1 {
        static Object o = Integer.valueOf(1);
    }

    public static class V2 {
        static Object o = Integer.valueOf(2);
    }

    // constants of the constant pool which take two entries, without a static initializer
    public static class NoInitializer {
        static final long L = 0x123456789L;
        static final double D = 1.5;
    }

    private static final String V1_NAME = V1.class.getName();

    private final StaticInitializerRegistry registry = new StaticInitializerRegistry();

    @Test
    public void classFromDirectoryIsRecorded() throws Exception {
        try (URLClassLoader classLoader = classLoader()) {
            loaded(classLoader, "file:/app/classes/", V1.class);
            Class<?> clazz = classLoader.loadClass(V1_NAME);
            assertFalse(redefining(clazz, V1.class).isChanged());
            assertTrue(redefining(clazz, V2.class).isChanged());
            assertNotNull(registry.getLastChange(clazz).getBefore());
        }
    }

    @Test
    public void classFromJarIsNotKnown() throws Exception {
        try (URLClassLoader classLoader = classLoader()) {
            loaded(classLoader, "file:/app/app.jar", V1.class);
            assertNull(redefining(classLoader.loadClass(V1_NAME), V2.class).getBefore());
        }
    }

    @Test
    public void classDefinedTwiceIsNotKnown() throws Exception {
        try (URLClassLoader classLoader = classLoader()) {
            loaded(classLoader, "file:/app/classes/", V1.class);
            loaded(classLoader, "file:/app/classes/", V2.class);
            loaded(classLoader, "file:/app/classes/", V1.class);
            assertNull(redefining(classLoader.loadClass(V1_NAME), V1.class).getBefore());
        }
    }

    @Test
    public void onlyAppliedChangeIsRecorded() throws Exception {
        try (URLClassLoader classLoader = classLoader()) {
            loaded(classLoader, "file:/app/classes/", V1.class);
            Class<?> clazz = classLoader.loadClass(V1_NAME);
            Change rejected = redefining(clazz, V2.class);
            Change change = redefining(clazz, V2.class);
            assertTrue(change.isChanged());
            // not the last one
            registry.applied(classLoader, V1_NAME, rejected);
            assertTrue(redefining(clazz, V2.class).isChanged());
            registry.applied(classLoader, V1_NAME, registry.getLastChange(clazz));
            assertFalse(redefining(clazz, V2.class).isChanged());
            registry.discard(classLoader, V1_NAME, registry.getLastChange(clazz));
            assertNull(redefining(clazz, V2.class).getBefore());
        }
    }

    @Test
    public void resultOfAgentRedefinition() throws Exception {
        try (URLClassLoader classLoader = classLoader()) {
            Class<?> clazz = classLoader.loadClass(V1_NAME);
            assertNull(redefining(clazz, V1.class).waitForResult());
            for (boolean succeeded : new boolean[]{true, false}) {
                registry.agentRedefinitionStarted();
                Change change = redefining(clazz, V1.class);
                registry.agentRedefinitionFinished(succeeded);
                assertEquals(succeeded, change.waitForResult());
            }
            assertNull(redefining(clazz, V1.class).waitForResult());
        }
    }

    @Test
    public void nestedAgentRedefinitionsHaveSeparateResults() throws Exception {
        try (URLClassLoader classLoader = classLoader()) {
            Class<?> clazz = classLoader.loadClass(V1_NAME);
            registry.agentRedefinitionStarted();
            Change outer = redefining(clazz, V1.class);
            registry.agentRedefinitionStarted();
            Change inner = redefining(clazz, V2.class);
            registry.agentRedefinitionFinished(true);
            registry.agentRedefinitionFinished(false);

            assertEquals(Boolean.TRUE, inner.waitForResult());
            assertEquals(Boolean.FALSE, outer.waitForResult());
            assertNull(redefining(clazz, V1.class).waitForResult());
        }
    }

    private Change redefining(Class<?> clazz, Class<?> version) throws Exception {
        registry.redefining(clazz, bytes(version));
        return registry.getLastChange(clazz);
    }

    @Test
    public void classLoaderIsNotRetained() throws Exception {
        URLClassLoader classLoader = classLoader();
        loaded(classLoader, "file:/app/classes/", V1.class);
        registry.redefining(classLoader.loadClass(V1_NAME), bytes(V2.class));
        WeakReference<ClassLoader> reference = new WeakReference<>(classLoader);
        classLoader.close();
        classLoader = null;
        for (int i = 0; i < 50 && reference.get() != null; i++) {
            System.gc();
            Thread.sleep(20);
        }
        assertNull(reference.get());
    }

    @Test
    public void staticInitializerIsFoundInConstantPool() throws Exception {
        Class<?>[] classes = {V1.class, NoInitializer.class, StaticInitializer.class, Object.class, String.class,
                Long.class, Double.class, Character.class, Math.class, java.util.concurrent.TimeUnit.class};
        for (Class<?> clazz : classes) {
            byte[] bytecode = bytes(clazz);
            boolean hasInitializer = new ClassFile(new DataInputStream(new ByteArrayInputStream(bytecode)))
                    .getStaticInitializer() != null;
            assertEquals(clazz.getName(), hasInitializer, StaticInitializerRegistry.mayHaveStaticInitializer(bytecode));
        }
        assertFalse(StaticInitializerRegistry.mayHaveStaticInitializer(bytes(NoInitializer.class)));
        assertTrue("not understood", StaticInitializerRegistry.mayHaveStaticInitializer(new byte[]{1, 2, 3}));
    }

    // the content of V2 stands for another version of V1
    private void loaded(ClassLoader classLoader, String location, Class<?> version) throws Exception {
        ProtectionDomain domain = new ProtectionDomain(new CodeSource(new URL(location), (Certificate[]) null), null);
        registry.loaded(classLoader, V1_NAME.replace('.', '/'), domain, bytes(version));
    }

    // defines V1 only when asked
    private static URLClassLoader classLoader() {
        return new URLClassLoader(new URL[]{V1.class.getProtectionDomain().getCodeSource().getLocation()}, null);
    }

    private static byte[] bytes(Class<?> clazz) throws Exception {
        try (InputStream input = clazz.getResourceAsStream("/" + clazz.getName().replace('.', '/') + ".class")) {
            ByteArrayOutputStream output = new ByteArrayOutputStream();
            byte[] buffer = new byte[4096];
            for (int n; (n = input.read(buffer)) > 0; ) {
                output.write(buffer, 0, n);
            }
            return output.toByteArray();
        }
    }
}
