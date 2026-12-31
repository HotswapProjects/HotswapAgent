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
package org.hotswap.agent.util;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.lang.ref.WeakReference;
import java.util.concurrent.CountDownLatch;

import org.junit.Test;

public class ClassLoaderSetTest {

    private final ClassLoaderSet set = new ClassLoaderSet();

    @Test
    public void addAndRemove() {
        ClassLoader classLoader = new ClassLoader() { };
        assertFalse(set.contains(classLoader));
        assertFalse(set.contains(null));
        assertTrue(set.add(classLoader));
        assertFalse(set.add(classLoader));
        assertTrue(set.contains(classLoader));
        assertFalse(set.contains(new ClassLoader() { }));
        assertTrue(set.remove(classLoader));
        assertFalse(set.contains(classLoader));
    }

    @Test
    public void forgetsUnloadedClassLoader() throws Exception {
        set.add(new ClassLoader() { });
        for (int i = 0; i < 50 && set.size() > 0; i++) {
            System.gc();
            Thread.sleep(20);
        }
        assertEquals(0, set.size());
    }

    @Test
    public void remembersClassLoaderInUseByFinalizer() throws Exception {
        Finalized.finalizing = new CountDownLatch(1);
        Finalized.checked = new CountDownLatch(1);
        WeakReference<ClassLoader> weak = addFinalized();
        try {
            for (int i = 0; i < 50 && Finalized.finalizing.getCount() > 0; i++) {
                System.gc();
                Thread.sleep(20);
            }
            assertEquals(0, Finalized.finalizing.getCount());
            assertNull(weak.get());
            assertTrue(set.contains(Finalized.classLoader));
        } finally {
            Finalized.checked.countDown();
            Finalized.classLoader = null;
        }
    }

    private WeakReference<ClassLoader> addFinalized() {
        Finalized object = new Finalized(new ClassLoader() { });
        set.add(object.used);
        return new WeakReference<>(object.used);
    }

    private static class Finalized {
        static volatile CountDownLatch finalizing;
        static volatile CountDownLatch checked;
        static volatile ClassLoader classLoader;
        final ClassLoader used;

        Finalized(ClassLoader used) {
            this.used = used;
        }

        @Override
        protected void finalize() throws Throwable {
            classLoader = used;
            finalizing.countDown();
            checked.await();
        }
    }
}
