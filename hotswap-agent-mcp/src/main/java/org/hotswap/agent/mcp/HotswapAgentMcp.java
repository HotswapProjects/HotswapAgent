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

import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.PrintStream;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import io.modelcontextprotocol.json.McpJsonDefaults;
import io.modelcontextprotocol.json.McpJsonMapper;
import io.modelcontextprotocol.server.McpServer;
import io.modelcontextprotocol.server.transport.StdioServerTransportProvider;
import io.modelcontextprotocol.spec.McpSchema.ServerCapabilities;

/**
 * MCP server over stdin and stdout. It reads the reload reports of the JVMs running HotswapAgent through JMX.
 */
public final class HotswapAgentMcp {

    private HotswapAgentMcp() {
    }

    public static void main(String[] args) {
        Options options;
        try {
            options = Options.parse(args);
        } catch (IllegalArgumentException e) {
            System.err.println(e.getMessage());
            System.err.println(Options.USAGE);
            System.exit(2);
            return;
        }
        if (options.help()) {
            System.out.println(Options.USAGE);
            return;
        }

        // only the protocol may write to stdout
        PrintStream out = System.out;
        System.setOut(System.err);

        McpJsonMapper json = McpJsonDefaults.getMapper();
        Tools tools = new Tools(new Agents(options), json);
        McpServer.sync(new StdioServerTransportProvider(json, exitAtEnd(System.in), out))
                .serverInfo("hotswap-agent", version())
                .instructions(Tools.INSTRUCTIONS)
                .capabilities(ServerCapabilities.builder().tools(false).build())
                .tools(tools.specifications())
                .build();
    }

    /**
     * The client ends the server by closing its stdin. A running wait_for_reload must not keep the process alive.
     */
    private static InputStream exitAtEnd(InputStream in) {
        return new FilterInputStream(in) {
            @Override
            public int read() throws IOException {
                return check(super.read());
            }

            @Override
            public int read(byte[] bytes, int offset, int length) throws IOException {
                return check(super.read(bytes, offset, length));
            }

            private int check(int result) {
                if (result == -1) {
                    // time to write the last responses
                    CompletableFuture.delayedExecutor(1, TimeUnit.SECONDS).execute(() -> System.exit(0));
                }
                return result;
            }
        };
    }

    private static String version() {
        String version = HotswapAgentMcp.class.getPackage().getImplementationVersion();
        return version != null ? version : "dev";
    }
}
