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
package org.hotswap.agent.plugin.spring.smartlifecyclebak;

import org.hotswap.agent.plugin.spring.smartlifecycle.LifecycleEvents;
import org.springframework.context.SmartLifecycle;

import java.util.concurrent.atomic.AtomicBoolean;

public class AtomicWorker implements SmartLifecycle {
    private final String name;
    private final AtomicBoolean active = new AtomicBoolean();

    public AtomicWorker(String name) {
        this.name = name;
    }

    @Override
    public void start() {
        LifecycleEvents.add("start " + name);
        active.set(true);
    }

    @Override
    public void stop() {
        LifecycleEvents.add("stop " + name);
        active.set(false);
    }

    @Override
    public boolean isRunning() {
        return active.get();
    }
}
