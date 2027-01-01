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

import java.io.IOException;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * Picks the JVM of a tool call and keeps the connections open.
 */
class Agents {

    interface Call<T> {
        T run(AgentConnection connection) throws IOException, ToolException;
    }

    // attach, connect and wait for the MXBean
    private static final long CONNECT_TIMEOUT_SECONDS = 20;

    static final ExecutorService EXECUTOR = Executors.newCachedThreadPool(task -> {
        Thread thread = new Thread(task, "hotswap-agent-mcp");
        thread.setDaemon(true);
        return thread;
    });

    // A cancelled Future can still be blocked in native attach or RMI. Keep it until its worker returns.
    private static final int MAX_CALLS = 32;
    private final Map<FutureTask<?>, String> active = new HashMap<>();

    private final Options options;

    // by pid or JMX URL
    private final Map<String, AgentConnection> connections = new HashMap<>();

    Agents(Options options) {
        this.options = options;
    }

    /**
     * @param pid            null for the default JVM
     * @param timeoutSeconds limit of the call itself
     */
    <T> T call(Long pid, long timeoutSeconds, Call<T> call) throws ToolException {
        String target = target(pid);
        return execute(target, CONNECT_TIMEOUT_SECONDS + timeoutSeconds, () -> run(target, call));
    }

    <T> T execute(String target, long timeoutSeconds, Callable<T> operation) throws ToolException {
        FutureTask<T> result = new FutureTask<>(operation);
        synchronized (active) {
            if (active.size() >= MAX_CALLS) {
                throw new ToolException("Too many pending JVM calls, try again later");
            }
            for (Map.Entry<FutureTask<?>, String> entry : active.entrySet()) {
                if (entry.getValue().equals(target) && entry.getKey().isCancelled()) {
                    throw new ToolException("JVM " + target + " has not responded to a previous call, try again later");
                }
            }
            active.put(result, target);
        }
        EXECUTOR.execute(() -> {
            try {
                result.run();
            } finally {
                synchronized (active) {
                    active.remove(result);
                }
            }
        });
        try {
            return result.get(timeoutSeconds, TimeUnit.SECONDS);
        } catch (TimeoutException e) {
            result.cancel(true);
            throw new ToolException("JVM " + target + " does not respond, it may be suspended");
        } catch (ExecutionException e) {
            if (e.getCause() instanceof ToolException failure) {
                throw failure;
            }
            throw new ToolException("Cannot read from JVM " + target, e.getCause());
        } catch (InterruptedException e) {
            result.cancel(true);
            Thread.currentThread().interrupt();
            throw new ToolException("Interrupted");
        }
    }

    private <T> T run(String target, Call<T> call) throws ToolException {
        AgentConnection cached;
        synchronized (connections) {
            cached = connections.get(target);
        }
        if (cached != null) {
            try {
                return call.run(cached);
            } catch (IOException e) {
                // the JVM ended, with --jmx-url another one can listen there now
                drop(target, cached);
            }
        }
        if (Thread.currentThread().isInterrupted()) {
            throw new ToolException("Interrupted");
        }
        AgentConnection connection = connect(target);
        try {
            if (Thread.currentThread().isInterrupted()) {
                throw new ToolException("Interrupted");
            }
            return call.run(connection);
        } catch (IOException e) {
            drop(target, connection);
            throw new ToolException("Lost the connection to JVM " + target + ", it may have ended", e);
        }
    }

    private String target(Long pid) throws ToolException {
        if (pid != null) {
            return pid.toString();
        }
        if (options.jmxUrl() != null) {
            return options.jmxUrl();
        }
        if (options.pid() != null) {
            return options.pid();
        }
        return select(LocalJvm.list());
    }

    static String select(LocalJvm.Found found) throws ToolException {
        List<LocalJvm> jvms = found.jvms();
        if (jvms.size() == 1 && found.unresponsive().isEmpty()) {
            return String.valueOf(jvms.get(0).pid());
        }
        String unresponsive = found.unresponsive().isEmpty() ? ""
                : ". These JVMs could not be inspected and may run it too: " + found.unresponsive();
        if (jvms.isEmpty()) {
            throw new ToolException("No local JVM with HotswapAgent 2.0.5 or newer was found"
                    + unresponsive);
        }
        throw new ToolException("Choose the JVM with the argument pid. JVMs with HotswapAgent: " + jvms + unresponsive);
    }

    private AgentConnection connect(String target) throws ToolException {
        String url = target.equals(options.jmxUrl()) ? target : LocalJvm.startManagementAgent(target);
        AgentConnection connection = AgentConnection.open(target, url);
        AgentConnection other;
        synchronized (connections) {
            other = connections.putIfAbsent(target, connection);
        }
        if (other != null) {
            // a concurrent call was faster
            connection.close();
            return other;
        }
        return connection;
    }

    private void drop(String target, AgentConnection connection) {
        synchronized (connections) {
            connections.remove(target, connection);
        }
        connection.close();
    }
}
