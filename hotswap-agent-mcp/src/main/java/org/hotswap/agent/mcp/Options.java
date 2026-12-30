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

/**
 * Command line options.
 *
 * @param pid    the JVM to use, null to find it
 * @param jmxUrl JMX service URL of the JVM to use, null to find it
 */
record Options(String pid, String jmxUrl, boolean help) {

    static final String USAGE = """
            Usage: java -jar hotswap-agent-mcp.jar [--pid <pid> | --jmx-url <url>]
              --pid      process id of the JVM to use when a tool call gives none
              --jmx-url  JMX service URL of the JVM to use when a tool call gives no pid,
                         e.g. service:jmx:rmi:///jndi/rmi://localhost:9010/jmxrmi
            Without an option the server uses the only local JVM which runs HotswapAgent.""";

    static Options parse(String... args) {
        String pid = null;
        String jmxUrl = null;
        for (int i = 0; i < args.length; i++) {
            String name = args[i];
            if (name.equals("--help") || name.equals("-h")) {
                return new Options(null, null, true);
            }
            String value = null;
            int equals = name.indexOf('=');
            if (equals > 0) {
                value = name.substring(equals + 1);
                name = name.substring(0, equals);
            }
            if (!name.equals("--pid") && !name.equals("--jmx-url")) {
                throw new IllegalArgumentException("Unknown option " + name);
            }
            if (value == null && i + 1 < args.length) {
                value = args[++i];
            }
            if (value == null || value.isEmpty()) {
                throw new IllegalArgumentException("Missing value of " + name);
            }
            if (name.equals("--pid")) {
                if (!value.matches("\\d+")) {
                    throw new IllegalArgumentException("Not a process id: " + value);
                }
                pid = value;
            } else {
                jmxUrl = value;
            }
        }
        if (pid != null && jmxUrl != null) {
            throw new IllegalArgumentException("Use either --pid or --jmx-url");
        }
        return new Options(pid, jmxUrl, false);
    }
}
