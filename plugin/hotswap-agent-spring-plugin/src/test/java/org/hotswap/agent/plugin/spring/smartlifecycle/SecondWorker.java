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

import org.springframework.stereotype.Component;

/**
 * Stops in another thread and reports it later, as the callback of SmartLifecycle allows.
 */
@Component
public class SecondWorker extends AbstractWorker {
    public SecondWorker(Engine engine) {
        super(engine);
    }

    @Override
    protected String name() {
        return "second";
    }

    @Override
    public int getPhase() {
        return 20;
    }

    @Override
    public void stop(Runnable callback) {
        new Thread(() -> {
            try {
                Thread.sleep(300);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            stop();
            callback.run();
        }).start();
    }
}
