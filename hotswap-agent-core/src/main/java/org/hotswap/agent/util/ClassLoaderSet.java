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

import java.lang.ref.PhantomReference;
import java.lang.ref.Reference;
import java.lang.ref.ReferenceQueue;
import java.util.HashMap;
import java.util.Map;

/**
 * Set of class loaders which does not keep them in memory, but remembers them until the JVM can unload them.
 * <p>
 * A set based on WeakHashMap forgets a class loader too early: the garbage collector clears weak references although an
 * object waiting for its finalizer still refers to the class loader. Its classes are loaded at least until the next garbage
 * collection, and a debugger redefines them.
 */
public class ClassLoaderSet {

    private final ReferenceQueue<ClassLoader> unloaded = new ReferenceQueue<>();
    // a phantom reference does not return the class loader, the identity hash code is the only way to recognize it
    private final Map<Integer, Entry> entries = new HashMap<>();

    public synchronized boolean add(ClassLoader classLoader) {
        removeUnloaded();
        int identity = System.identityHashCode(classLoader);
        if (entries.containsKey(identity)) {
            return false;
        }
        entries.put(identity, new Entry(classLoader, identity, unloaded));
        return true;
    }

    public synchronized boolean remove(ClassLoader classLoader) {
        removeUnloaded();
        return entries.remove(System.identityHashCode(classLoader)) != null;
    }

    public synchronized boolean contains(ClassLoader classLoader) {
        removeUnloaded();
        return classLoader != null && entries.containsKey(System.identityHashCode(classLoader));
    }

    synchronized int size() {
        removeUnloaded();
        return entries.size();
    }

    private void removeUnloaded() {
        Reference<? extends ClassLoader> reference;
        while ((reference = unloaded.poll()) != null) {
            Entry entry = (Entry) reference;
            entries.remove(entry.identity, entry);
        }
    }

    private static class Entry extends PhantomReference<ClassLoader> {
        final Integer identity;

        Entry(ClassLoader classLoader, int identity, ReferenceQueue<ClassLoader> queue) {
            super(classLoader, queue);
            this.identity = identity;
        }
    }
}
