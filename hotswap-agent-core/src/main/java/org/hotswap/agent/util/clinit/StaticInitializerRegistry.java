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

import java.io.ByteArrayInputStream;
import java.io.DataInputStream;
import java.nio.charset.StandardCharsets;
import java.security.ProtectionDomain;
import java.util.Collection;
import java.util.HashMap;
import java.util.Map;
import java.util.WeakHashMap;
import java.util.concurrent.atomic.AtomicLong;

import org.hotswap.agent.javassist.bytecode.ClassFile;
import org.hotswap.agent.logging.AgentLogger;
import org.hotswap.agent.util.RedefinedClassRegistry;
import org.hotswap.agent.util.clinit.StaticInitializer.Snapshot;

/**
 * Remembers digests of the static initializers the static fields of classes have their values from.
 * <p>
 * Recorded are the classes loaded from class directories, and any class redefined, from the bytecode before it is
 * transformed by HotswapAgent. The record of a redefined class is replaced only when it is known that the redefinition
 * succeeded and what follows from the change was done, so a rejected redefinition leaves it as it is:
 * <ul>
 * <li>ClassInitPlugin marks the new version of a class and finds the mark in the class after the redefinition, whoever
 * redefines it (see {@link org.hotswap.agent.annotation.ClassInitVersion}),
 * <li>a class without the static initializer cannot be marked. The success of its redefinition is known only when
 * HotswapAgent does it, otherwise the record is discarded.
 * </ul>
 */
public class StaticInitializerRegistry {

    private static final AgentLogger LOGGER = AgentLogger.getLogger(StaticInitializerRegistry.class);

    private static final byte[] CLINIT = "<clinit>".getBytes(StandardCharsets.US_ASCII);

    private static final AtomicLong LAST_VERSION = new AtomicLong();

    // the analysis may load classes of the agent, which calls the transformer again
    private final ThreadLocal<Boolean> analyzing = new ThreadLocal<>();

    // class loader -> class name -> entry
    private final Map<ClassLoader, Map<String, Entry>> entries = new WeakHashMap<>();

    private static class Entry {
        // null if not known
        Snapshot current;
        Change pending;
    }

    /**
     * A redefinition which changes the static initializer or the previous one is not known.
     */
    public static final class Change {
        private final Snapshot before;
        private final Snapshot after;
        private final long version = nextVersion();
        private boolean marked;
        private Runnable onRedefined;

        private Change(Snapshot before, Snapshot after) {
            this.before = before;
            this.after = after;
        }

        /**
         * @return the static initializer the values of static fields come from or null if it is not known
         */
        public Snapshot getBefore() {
            return before;
        }

        public Snapshot getAfter() {
            return after;
        }

        /**
         * @return number of the version of the class, to mark it
         */
        public long getVersion() {
            return version;
        }

        /**
         * The new version of the class is marked, {@link #applied(ClassLoader, String, Change)} is called when the mark
         * is found.
         */
        public void setMarked() {
            marked = true;
        }

        /**
         * @param onRedefined called after the class, which cannot be marked, was successfully redefined. It must not
         *                    refer to the class or its class loader.
         */
        public void setOnRedefined(Runnable onRedefined) {
            this.onRedefined = onRedefined;
        }
    }

    /**
     * @return number of a version of a class, greater than the previous ones
     */
    public static long nextVersion() {
        return LAST_VERSION.incrementAndGet();
    }

    /**
     * Called for every class loaded, before the class is defined.
     *
     * @param className the class name in the internal form, e.g. java/lang/String
     */
    public void loaded(ClassLoader classLoader, String className, ProtectionDomain protectionDomain, byte[] bytecode) {
        if (classLoader == null || className == null || isIgnored(className) || analyzing.get() != null
                || !RedefinedClassRegistry.isFromDirectory(protectionDomain)) {
            return;
        }
        Snapshot snapshot = snapshot(className, bytecode);
        synchronized (entries) {
            Map<String, Entry> classes = entries.computeIfAbsent(classLoader, k -> new HashMap<>());
            Entry entry = classes.get(className);
            if (entry == null) {
                entry = new Entry();
                entry.current = snapshot;
                classes.put(className, entry);
            } else if (entry.current != null && !entry.current.isSame(snapshot)) {
                // defined more than once, it is not known which definition succeeded
                entry.current = null;
                entry.pending = null;
            }
        }
    }

    /**
     * Called for every redefinition before it is done.
     */
    public void redefining(Class<?> clazz, byte[] bytecode) {
        ClassLoader classLoader = clazz.getClassLoader();
        String className = internalName(clazz);
        if (classLoader == null || bytecode == null || isIgnored(className) || analyzing.get() != null) {
            return;
        }
        Snapshot after = snapshot(className, bytecode);
        synchronized (entries) {
            Entry entry = entries.computeIfAbsent(classLoader, k -> new HashMap<>())
                    .computeIfAbsent(className, k -> new Entry());
            if (entry.pending != null && !entry.pending.marked) {
                // redefined e.g. by a debugger, it is not known whether it succeeded
                entry.current = null;
            }
            entry.pending = after == null || !after.isSame(entry.current) ? new Change(entry.current, after) : null;
        }
    }

    /**
     * @return the change of the class being redefined, or null if its static initializer does not change or the new
     * one is not understood
     */
    public Change getChange(Class<?> clazz) {
        Change change = getPending(clazz);
        return change != null && change.after != null ? change : null;
    }

    private Change getPending(Class<?> clazz) {
        synchronized (entries) {
            Entry entry = entry(clazz.getClassLoader(), internalName(clazz));
            return entry != null ? entry.pending : null;
        }
    }

    /**
     * The class was redefined and what follows from the change was done.
     */
    public void applied(ClassLoader classLoader, String className, Change change) {
        synchronized (entries) {
            Entry entry = entry(classLoader, className.replace('.', '/'));
            if (entry != null && entry.pending == change) {
                entry.current = change.after;
                entry.pending = null;
            }
        }
    }

    /**
     * It is not known whether the class was redefined.
     */
    public void discard(ClassLoader classLoader, String className, Change change) {
        synchronized (entries) {
            Entry entry = entry(classLoader, className.replace('.', '/'));
            if (entry != null && entry.pending == change) {
                entry.current = null;
                entry.pending = null;
            }
        }
    }

    /**
     * HotswapAgent successfully redefined the classes.
     */
    public void redefined(Collection<Class<?>> classes) {
        for (Class<?> clazz : classes) {
            Change change = getPending(clazz);
            if (change != null && !change.marked) {
                applied(clazz.getClassLoader(), clazz.getName(), change);
                if (change.onRedefined != null) {
                    change.onRedefined.run();
                }
            }
        }
    }

    /**
     * The JVM rejected a redefinition done by HotswapAgent.
     */
    public void rejected(Collection<Class<?>> classes) {
        synchronized (entries) {
            for (Class<?> clazz : classes) {
                Entry entry = entry(clazz.getClassLoader(), internalName(clazz));
                if (entry != null) {
                    entry.pending = null;
                }
            }
        }
    }

    private Entry entry(ClassLoader classLoader, String className) {
        Map<String, Entry> classes = entries.get(classLoader);
        return classes != null ? classes.get(className) : null;
    }

    private Snapshot snapshot(String className, byte[] bytecode) {
        if (!contains(bytecode, CLINIT)) {
            return Snapshot.EMPTY;
        }
        analyzing.set(Boolean.TRUE);
        try {
            return StaticInitializer.snapshot(new ClassFile(new DataInputStream(new ByteArrayInputStream(bytecode))));
        } catch (Exception | LinkageError e) {
            LOGGER.debug("Static initializer of {} is not understood.", e, className);
            return null;
        } finally {
            analyzing.remove();
        }
    }

    private static boolean contains(byte[] bytes, byte[] part) {
        next:
        for (int i = 0; i <= bytes.length - part.length; i++) {
            for (int j = 0; j < part.length; j++) {
                if (bytes[i + j] != part[j]) {
                    continue next;
                }
            }
            return true;
        }
        return false;
    }

    private static String internalName(Class<?> clazz) {
        return clazz.getName().replace('.', '/');
    }

    /**
     * Generated classes, and anonymous classes: the bytecode of these may be exchanged by AnonymousClassPatch plugin.
     */
    private static boolean isIgnored(String className) {
        if (className.contains("$$")) {
            return true;
        }
        int i = className.length() - 1;
        while (i > 0 && className.charAt(i) >= '0' && className.charAt(i) <= '9') {
            i--;
        }
        return i < className.length() - 1 && className.charAt(i) == '$';
    }
}
