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

import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.lang.ref.WeakReference;
import java.net.URL;
import java.net.URLClassLoader;
import java.security.CodeSource;
import java.security.ProtectionDomain;
import java.security.cert.Certificate;
import java.util.Collections;

import org.junit.Test;

public class StaticInitializerRegistryTest {

    public static class V1 {
        static Object o = Integer.valueOf(1);
    }

    public static class V2 {
        static Object o = Integer.valueOf(2);
    }

    private static final String V1_NAME = V1.class.getName();

    private final StaticInitializerRegistry registry = new StaticInitializerRegistry();

    @Test
    public void classFromDirectoryIsRecorded() throws Exception {
        try (URLClassLoader classLoader = classLoader()) {
            loaded(classLoader, "file:/app/classes/", V1.class);
            Class<?> clazz = classLoader.loadClass(V1_NAME);
            registry.redefining(clazz, bytes(V1.class));
            assertNull(registry.getChange(clazz));
            registry.redefining(clazz, bytes(V2.class));
            assertNotNull(registry.getChange(clazz).getBefore());
        }
    }

    @Test
    public void classFromJarIsNotKnown() throws Exception {
        try (URLClassLoader classLoader = classLoader()) {
            loaded(classLoader, "file:/app/app.jar", V1.class);
            Class<?> clazz = classLoader.loadClass(V1_NAME);
            registry.redefining(clazz, bytes(V2.class));
            assertNull(registry.getChange(clazz).getBefore());
        }
    }

    @Test
    public void classDefinedTwiceIsNotKnown() throws Exception {
        try (URLClassLoader classLoader = classLoader()) {
            loaded(classLoader, "file:/app/classes/", V1.class);
            loaded(classLoader, "file:/app/classes/", V2.class);
            loaded(classLoader, "file:/app/classes/", V1.class);
            Class<?> clazz = classLoader.loadClass(V1_NAME);
            registry.redefining(clazz, bytes(V1.class));
            assertNull(registry.getChange(clazz).getBefore());
        }
    }

    @Test
    public void rejectedRedefinitionIsNotRecorded() throws Exception {
        try (URLClassLoader classLoader = classLoader()) {
            loaded(classLoader, "file:/app/classes/", V1.class);
            Class<?> clazz = classLoader.loadClass(V1_NAME);
            registry.redefining(clazz, bytes(V2.class));
            registry.rejected(Collections.<Class<?>>singleton(clazz));
            registry.redefining(clazz, bytes(V1.class));
            assertNull(registry.getChange(clazz));
        }
    }

    @Test
    public void redefinitionOfUnknownResultIsDiscarded() throws Exception {
        try (URLClassLoader classLoader = classLoader()) {
            loaded(classLoader, "file:/app/classes/", V1.class);
            Class<?> clazz = classLoader.loadClass(V1_NAME);
            registry.redefining(clazz, bytes(V2.class)); // by a debugger, the class is not marked
            registry.redefining(clazz, bytes(V2.class));
            assertNull(registry.getChange(clazz).getBefore());
            registry.redefined(Collections.<Class<?>>singleton(clazz));
            registry.redefining(clazz, bytes(V2.class));
            assertNull(registry.getChange(clazz));
        }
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
