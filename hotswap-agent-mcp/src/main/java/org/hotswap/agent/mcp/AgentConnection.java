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
import java.lang.management.ManagementFactory;
import java.util.concurrent.TimeUnit;

import javax.management.InstanceNotFoundException;
import javax.management.JMException;
import javax.management.MBeanServerConnection;
import javax.management.MalformedObjectNameException;
import javax.management.ObjectName;
import javax.management.remote.JMXConnector;
import javax.management.remote.JMXConnectorFactory;
import javax.management.remote.JMXServiceURL;

/**
 * JMX connection to the HotswapAgent MXBean of a JVM. It uses only open types, not the classes of the agent.
 */
class AgentConnection {

    // the agent looks for the platform MBean server every 3 seconds
    private static final long REGISTRATION_TIMEOUT_SECONDS = 10;

    private static final ObjectName NAME;

    static {
        try {
            NAME = new ObjectName("org.hotswap.agent:type=HotswapAgent");
        } catch (MalformedObjectNameException e) {
            throw new ExceptionInInitializerError(e);
        }
    }

    private final String target;
    private final JMXConnector connector;
    private final MBeanServerConnection server;

    private AgentConnection(String target, JMXConnector connector) throws IOException {
        this.target = target;
        this.connector = connector;
        this.server = connector.getMBeanServerConnection();
    }

    /**
     * Connect and wait until the agent registers its MXBean.
     */
    static AgentConnection open(String target, String url) throws ToolException {
        JMXConnector connector = null;
        try {
            connector = JMXConnectorFactory.connect(new JMXServiceURL(url));
            AgentConnection connection = new AgentConnection(target, connector);
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(REGISTRATION_TIMEOUT_SECONDS);
            while (!connection.server.isRegistered(NAME)) {
                if (System.nanoTime() - deadline > 0) {
                    throw new ToolException("JVM " + target + " has no HotswapAgent MXBean. It needs HotswapAgent 2.0.5"
                            + " or newer without -Dhotswapagent.jmx=false");
                }
                Thread.sleep(200);
            }
            connector = null;
            return connection;
        } catch (IOException | SecurityException e) {
            throw new ToolException("Cannot connect to JVM " + target, e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new ToolException("Interrupted while connecting to JVM " + target);
        } finally {
            if (connector != null) {
                close(connector);
            }
        }
    }

    /** @return pid or JMX URL */
    String target() {
        return target;
    }

    /**
     * Tells a restarted JVM from the previous one, its reload ids start again. It is read each time: with a fixed RMI
     * port the JMX client connects to the new JVM without an exception.
     */
    long jvmStartTime() throws IOException, ToolException {
        try {
            return (Long) server.getAttribute(new ObjectName(ManagementFactory.RUNTIME_MXBEAN_NAME), "StartTime");
        } catch (JMException | RuntimeException e) {
            throw failure("StartTime", e);
        }
    }

    /**
     * @return the attribute as maps, lists and simple values
     */
    Object attribute(String name) throws IOException, ToolException {
        try {
            return OpenTypes.toJson(server.getAttribute(NAME, name));
        } catch (JMException | RuntimeException e) {
            throw failure(name, e);
        }
    }

    /**
     * Call an operation whose parameters are of type long.
     */
    Object invoke(String operation, long... arguments) throws IOException, ToolException {
        Object[] parameters = new Object[arguments.length];
        String[] signature = new String[arguments.length];
        for (int i = 0; i < arguments.length; i++) {
            parameters[i] = arguments[i];
            signature[i] = "long";
        }
        try {
            return OpenTypes.toJson(server.invoke(NAME, operation, parameters, signature));
        } catch (JMException | RuntimeException e) {
            throw failure(operation, e);
        }
    }

    /**
     * @throws IOException if the connection must be opened again
     */
    private ToolException failure(String member, Exception e) throws IOException {
        if (e instanceof InstanceNotFoundException) {
            // the JMX client has connected to a restarted JVM, whose agent has not registered the MXBean yet
            throw new IOException("no HotswapAgent MXBean", e);
        }
        return new ToolException("JVM " + target + " failed to return " + member, e);
    }

    void close() {
        close(connector);
    }

    private static void close(JMXConnector connector) {
        try {
            connector.close();
        } catch (IOException e) {
            // the JVM has ended
        }
    }
}
