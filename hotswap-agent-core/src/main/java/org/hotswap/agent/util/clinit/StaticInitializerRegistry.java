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
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.WeakHashMap;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import org.hotswap.agent.javassist.bytecode.ClassFile;
import org.hotswap.agent.logging.AgentLogger;
import org.hotswap.agent.util.RedefinedClassRegistry;
import org.hotswap.agent.util.clinit.StaticInitializer.Snapshot;

/**
 * Remembers digests of the static initializers the static fields of classes have their values from.
 * <p>
 * Recorded are the classes loaded from class directories, and any class redefined, from the bytecode before it is
 * transformed by HotswapAgent. The record of a redefined class is replaced only when it is known that the redefinition
 * succeeded and what follows from the change was done, so a rejected redefinition leaves it as it is. Whether it
 * succeeded is told by {@link org.hotswap.agent.util.RedefinitionCounter}, whoever redefines the class. If the JVM does
 * not allow that, only the redefinitions done by HotswapAgent are known, after other ones the record is discarded.
 */
public class StaticInitializerRegistry {

    private static final AgentLogger LOGGER = AgentLogger.getLogger(StaticInitializerRegistry.class);

    private static final byte[] CLINIT = "<clinit>".getBytes(StandardCharsets.US_ASCII);

    // the analysis may load classes of the agent, which calls the transformer again
    private final ThreadLocal<Boolean> analyzing = new ThreadLocal<>();

    // class loader -> class name -> entry
    private final Map<ClassLoader, Map<String, Entry>> entries = new WeakHashMap<>();

    private static class Entry {
        // null if not known
        Snapshot current;
        // null if it was not redefined
        Change last;
    }

    // changes of the classes HotswapAgent redefines in the current thread
    private final ThreadLocal<List<Change>> agentChanges = new ThreadLocal<>();

    /**
     * A redefinition of a class.
     */
    public static final class Change {
        private final Snapshot before;
        private final Snapshot after;
        // only when HotswapAgent redefines the class
        private final CompletableFuture<Boolean> result;

        private Change(Snapshot before, Snapshot after, boolean byAgent) {
            this.before = before;
            this.after = after;
            this.result = byAgent ? new CompletableFuture<Boolean>() : null;
        }

        /**
         * @return the static initializer the values of static fields come from or null if it is not known
         */
        public Snapshot getBefore() {
            return before;
        }

        /**
         * @return the new static initializer or null if it is not understood
         */
        public Snapshot getAfter() {
            return after;
        }

        /**
         * @return true if the static initializer changes or it is not known
         */
        public boolean isChanged() {
            return before == null || after == null || !after.isSame(before);
        }

        /**
         * Wait until HotswapAgent redefines the class.
         *
         * @return whether the redefinition succeeded, null if someone else redefines the class
         */
        public Boolean waitForResult() {
            try {
                return result != null ? result.get(10, TimeUnit.SECONDS) : null;
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return null;
            } catch (ExecutionException | TimeoutException e) {
                return null;
            }
        }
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
            List<Change> changes = agentChanges.get();
            entry.last = new Change(entry.current, after, changes != null);
            if (changes != null) {
                changes.add(entry.last);
            }
        }
    }

    /**
     * @return the last redefinition of the class, or null if the class is not recorded
     */
    public Change getLastChange(Class<?> clazz) {
        return getLastChange(clazz.getClassLoader(), clazz.getName());
    }

    /**
     * @return the last redefinition of the class, or null if the class is not recorded
     */
    public Change getLastChange(ClassLoader classLoader, String className) {
        synchronized (entries) {
            Entry entry = entry(classLoader, className.replace('.', '/'));
            return entry != null ? entry.last : null;
        }
    }

    /**
     * The class was redefined and what follows from the change was done.
     */
    public void applied(ClassLoader classLoader, String className, Change change) {
        setCurrent(classLoader, className, change, change.after);
    }

    /**
     * It is not known whether the class was redefined.
     */
    public void discard(ClassLoader classLoader, String className, Change change) {
        setCurrent(classLoader, className, change, null);
    }

    private void setCurrent(ClassLoader classLoader, String className, Change change, Snapshot snapshot) {
        synchronized (entries) {
            Entry entry = entry(classLoader, className.replace('.', '/'));
            if (entry != null && entry.last == change) {
                entry.current = snapshot;
            }
        }
    }

    /**
     * HotswapAgent is going to redefine classes in the current thread. {@link #agentRedefinitionFinished(boolean)} must
     * follow.
     */
    public void agentRedefinitionStarted() {
        agentChanges.set(new ArrayList<Change>());
    }

    public void agentRedefinitionFinished(boolean succeeded) {
        List<Change> changes = agentChanges.get();
        agentChanges.remove();
        for (Change change : changes) {
            change.result.complete(succeeded);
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
