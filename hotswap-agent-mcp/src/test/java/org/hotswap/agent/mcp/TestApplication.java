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
package org.hotswap.agent.mcp;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import org.hotswap.agent.config.PluginManager;
import org.hotswap.agent.reload.ReloadTracker;

/**
 * The application whose classes are reloaded, started by {@link HotswapAgentMcpIT} with the agent.
 */
public class TestApplication {

    public static void main(String[] args) throws Exception {
        Class.forName("Greeting");
        Class.forName("Settings");
        System.out.println("started");
        // ends with the test
        int command;
        while ((command = System.in.read()) != -1) {
            PluginManager manager = PluginManager.getInstance();
            ReloadTracker tracker = manager.getReloadTracker();
            // Hold the scheduler while constructing a known history through the real tracker.
            manager.getScheduler().onRedefinitionStepStarted();
            try {
                for (int i = 0; i < command; i++) {
                    tracker.agentRedefinitionStarted();
                    tracker.agentRedefinitionFinished(List.of(Class.forName("Greeting")), null);
                    if (command > 1) {
                        tracker.update(tracker.getChangeCount(), true, () -> "");
                    }
                }
                Files.createFile(Path.of("ready"));
                if (command == 1) {
                    System.in.read();
                }
            } finally {
                manager.getScheduler().onRedefinitionStepFinished();
            }
        }
    }
}
