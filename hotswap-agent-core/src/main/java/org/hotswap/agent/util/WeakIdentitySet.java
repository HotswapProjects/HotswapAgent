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

import java.lang.ref.Reference;
import java.lang.ref.ReferenceQueue;
import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/** Tracks live instances without calling application hashCode or equals methods. */
public final class WeakIdentitySet {
    private final ReferenceQueue<Object> collected = new ReferenceQueue<>();
    private final Set<Entry> entries = new HashSet<>();

    public synchronized void add(Object instance) {
        removeCollected();
        entries.add(new Entry(instance, collected));
    }

    public synchronized List<Object> snapshot() {
        removeCollected();
        List<Object> live = new ArrayList<>(entries.size());
        for (Entry entry : entries) {
            Object instance = entry.get();
            if (instance != null) {
                live.add(instance);
            }
        }
        return live;
    }

    private void removeCollected() {
        Reference<?> entry;
        while ((entry = collected.poll()) != null) {
            entries.remove(entry);
        }
    }

    private static final class Entry extends WeakReference<Object> {
        private final int hash;

        Entry(Object instance, ReferenceQueue<Object> queue) {
            super(instance, queue);
            hash = System.identityHashCode(instance);
        }

        @Override
        public int hashCode() {
            return hash;
        }

        @Override
        public boolean equals(Object other) {
            if (this == other) {
                return true;
            }
            Object instance = get();
            return instance != null && other instanceof Entry && instance == ((Entry) other).get();
        }
    }
}
