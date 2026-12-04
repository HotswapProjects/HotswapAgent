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
package org.hotswap.agent.plugin.spring.smartlifecycle;

import org.springframework.context.Lifecycle;
import org.springframework.stereotype.Component;

/**
 * A Lifecycle bean, not a SmartLifecycle: the context starts it only on start(), not on refresh.
 */
@Component
public class PlainWorker implements Lifecycle {
    private final Engine engine;
    private volatile boolean running;

    public PlainWorker(Engine engine) {
        this.engine = engine;
    }

    @Override
    public void start() {
        LifecycleEvents.add("start plain");
        running = true;
    }

    @Override
    public void stop() {
        LifecycleEvents.add("stop plain");
        running = false;
    }

    @Override
    public boolean isRunning() {
        return running;
    }
}
