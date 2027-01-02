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

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.io.BufferedReader;
import java.io.File;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.Writer;
import java.lang.management.ManagementFactory;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

import javax.tools.ToolProvider;

import com.sun.management.HotSpotDiagnosticMXBean;
import io.modelcontextprotocol.client.McpClient;
import io.modelcontextprotocol.client.McpSyncClient;
import io.modelcontextprotocol.client.transport.ServerParameters;
import io.modelcontextprotocol.client.transport.StdioClientTransport;
import io.modelcontextprotocol.json.McpJsonDefaults;
import io.modelcontextprotocol.spec.McpSchema.CallToolRequest;
import io.modelcontextprotocol.spec.McpSchema.CallToolResult;
import io.modelcontextprotocol.spec.McpSchema.TextContent;
import io.modelcontextprotocol.spec.McpSchema.Tool;
import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

/**
 * Runs the packaged server against a JVM with the agent. A JVM without enhanced redefinition rejects the change of a
 * static initializer, because the agent adds a method for it.
 */
public class HotswapAgentMcpIT {

    private static final String JAVA = Path.of(System.getProperty("java.home"), "bin", "java").toString();

    @Rule
    public TemporaryFolder folder = new TemporaryFolder();

    private Process application;
    private McpSyncClient client;

    @Before
    public void start() throws Exception {
        compileGreeting("one");
        compileSettings("one");
        application = startApplication();
        client = client("--pid", String.valueOf(application.pid()));
    }

    @After
    public void stop() throws Exception {
        try {
            if (client != null) {
                client.close();
            }
        } finally {
            stop(application);
        }
    }

    @Test
    public void reportsReload() throws Exception {
        Map<String, Object> before = call("get_last_reload", Map.of());
        String start = since(before);
        assertTrue(start, start.startsWith("0@"));
        assertNull(before.get("lastReload"));

        compileGreeting("two");
        Map<String, Object> result = call("wait_for_reload", Map.of("since", start));
        String first = since(result);
        assertTrue(first, first.startsWith("1@"));
        Map<String, Object> reload = list(result.get("reloads")).get(0);
        assertEquals(result.toString(), "FINISHED", reload.get("state"));
        Map<String, Object> greeting = list(reload.get("classes")).get(0);
        assertEquals("Greeting", greeting.get("className"));
        assertEquals("REDEFINED", greeting.get("status"));
        assertEquals("AGENT", greeting.get("source"));

        assertEquals(reload, call("get_last_reload", Map.of()).get("lastReload"));
        assertEquals(List.of(reload), call("get_reloads", Map.of()).get("reloads"));
        assertEquals(List.of(), call("get_reloads", Map.of("since", first)).get("reloads"));

        compileSettings("two");
        result = call("wait_for_reload", Map.of("since", first));
        String second = since(result);
        assertTrue(second, second.startsWith("2@"));
        reload = list(result.get("reloads")).get(0);
        Map<String, Object> settings = list(reload.get("classes")).get(0);
        assertEquals("Settings", settings.get("className"));
        if (enhancedRedefinition()) {
            assertEquals(result.toString(), "REDEFINED", settings.get("status"));
            assertEquals(List.of("NAME"), ((Map<?, ?>) settings.get("staticFields")).get("notReinitialized"));
        } else {
            assertEquals(result.toString(), "FINISHED_WITH_ERRORS", reload.get("state"));
            assertEquals("REJECTED", settings.get("status"));
            assertTrue(settings.toString(), settings.get("error").toString().contains("attempted to add a method"));
        }

        Map<String, Object> timeout = call("wait_for_reload", Map.of("since", second, "timeout_seconds", 1));
        assertEquals(timeout.toString(), true, timeout.get("timedOut"));
        assertEquals(second, timeout.get("nextSince"));
    }

    private void prepareReloads(int count) throws Exception {
        application.getOutputStream().write(count);
        application.getOutputStream().flush();
        Path ready = folder.getRoot().toPath().resolve("ready");
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (!Files.exists(ready)) {
            assertTrue("application failed to prepare reloads", application.isAlive() && System.nanoTime() < deadline);
            Thread.sleep(20);
        }
    }

    @Test
    public void skipsEarlierReloadOfSameClass() throws Exception {
        String start = since(call("get_last_reload", Map.of()));
        prepareReloads(1);
        Map<String, Object> busy = call("get_last_reload", Map.of());
        assertEquals(true, busy.get("reloadInProgress"));
        application.getOutputStream().write(0);
        application.getOutputStream().flush();
        String first = since(call("wait_for_reload", Map.of("since", start)));
        assertEquals(first, since(busy));
        assertTrue(busy.containsKey("hint"));
        compileGreeting("three");
        assertTrue(since(call("wait_for_reload", Map.of("since", since(busy)))).startsWith("2@"));
    }

    @Test
    public void reportsMissingHistory() throws Exception {
        String start = since(call("get_last_reload", Map.of()));
        prepareReloads(21);
        for (String tool : List.of("get_reloads", "wait_for_reload")) {
            Map<String, Object> result = call(tool, Map.of("since", start));
            assertEquals(20, list(result.get("reloads")).size());
            assertEquals(1, result.get("omittedReloads"));
        }
        assertFalse(call("get_reloads", Map.of()).containsKey("omittedReloads"));
    }

    @Test
    public void describesAgent() throws Exception {
        assertEquals(List.of("get_configuration", "get_last_reload", "get_plugins", "get_reloads", "list_jvms", "wait_for_reload"),
                client.listTools().tools().stream().map(Tool::name).sorted().toList());

        Map<String, Object> jvm = list(call("list_jvms", Map.of()).get("jvms")).stream()
                .filter(item -> ((Number) item.get("pid")).longValue() == application.pid()).findFirst().orElseThrow();
        assertEquals(TestApplication.class.getName(), jvm.get("mainClass"));
        assertEquals(folder.getRoot().getCanonicalPath(), jvm.get("workingDirectory"));
        assertFalse(jvm.get("agentVersion").toString().isEmpty());

        Map<String, Object> plugins = call("get_plugins", Map.of());
        assertTrue(plugins.toString(), plugins.values().stream().anyMatch(names -> ((List<?>) names).contains("Hotswapper")));
        Map<String, Object> configuration = call("get_configuration", Map.of());
        assertTrue(configuration.toString(), configuration.values().stream()
                .anyMatch(properties -> "true".equals(((Map<?, ?>) properties).get("autoHotswap"))));
    }

    @Test
    public void explainsFailures() throws Exception {
        assertError("wait_for_reload", Map.of("since", "5"), "nextSince of a previous result");
        // the JVM of the test runs without the agent
        assertError("get_last_reload", Map.of("pid", ProcessHandle.current().pid()), "does not run HotswapAgent");

        call("get_last_reload", Map.of());
        stop(application);
        assertError("get_last_reload", Map.of(), "JVM " + application.pid());
    }

    @Test
    public void rejectsCursorFromAnotherRunningJvm() throws Exception {
        String start = since(call("get_last_reload", Map.of()));
        Process other = startApplication();
        try {
            for (String tool : List.of("get_reloads", "wait_for_reload")) {
                assertError(tool, Map.of("pid", other.pid(), "since", start), "is from another JVM");
            }
        } finally {
            stop(other);
        }
    }

    @Test
    public void noticesRestartBehindJmxUrl() throws Exception {
        noticesRestart(false);
    }

    /** The JMX client connects to the new JVM by itself, without an exception. */
    @Test
    public void noticesRestartBehindJmxUrlWithFixedRmiPort() throws Exception {
        noticesRestart(true);
    }

    private void noticesRestart(boolean fixedRmiPort) throws Exception {
        stop(application);
        int port;
        try (ServerSocket socket = new ServerSocket(0)) {
            port = socket.getLocalPort();
        }
        String[] jmx = {"-Dcom.sun.management.jmxremote.port=" + port,
                "-Dcom.sun.management.jmxremote.rmi.port=" + (fixedRmiPort ? port : 0), "-Dcom.sun.management.jmxremote.host=127.0.0.1",
                "-Djava.rmi.server.hostname=127.0.0.1", "-Dcom.sun.management.jmxremote.authenticate=false",
                "-Dcom.sun.management.jmxremote.ssl=false"};
        client.close();
        client = client("--jmx-url", "service:jmx:rmi:///jndi/rmi://127.0.0.1:" + port + "/jmxrmi");
        application = startApplication(jmx);
        String since = since(call("get_last_reload", Map.of()));
        stop(application);

        application = startApplication(jmx);
        // the ids start again
        assertError("wait_for_reload", Map.of("since", since), "is from another JVM");
        assertTrue(since(call("get_last_reload", Map.of())).startsWith("0@"));
    }

    /** The client closes stdin and expects the server to end, also when a call is running. */
    @Test
    public void endsWithClient() throws Exception {
        String since = since(call("get_last_reload", Map.of()));
        Process server = new ProcessBuilder(JAVA, "-jar", System.getProperty("mcpJar"), "--pid", String.valueOf(application.pid()))
                .redirectError(ProcessBuilder.Redirect.INHERIT).start();
        try (BufferedReader out = server.inputReader(StandardCharsets.UTF_8); Writer in = server.outputWriter(StandardCharsets.UTF_8)) {
            in.write("""
                    {"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":"2025-06-18","capabilities":{},\
                    "clientInfo":{"name":"test","version":"1"}}}
                    {"jsonrpc":"2.0","method":"notifications/initialized"}
                    """);
            in.flush();
            assertTrue(out.readLine().contains("hotswap-agent"));
            in.write("""
                    {"jsonrpc":"2.0","id":2,"method":"tools/call","params":{"name":"wait_for_reload",\
                    "arguments":{"since":"%s","timeout_seconds":60}}}
                    """.formatted(since));
            in.flush();
            Thread.sleep(1000);
            in.close();
            assertTrue("the server still runs", server.waitFor(15, TimeUnit.SECONDS));
        } finally {
            server.destroyForcibly();
        }
    }

    private McpSyncClient client(String... options) {
        ServerParameters parameters = ServerParameters.builder(JAVA)
                .args(concat(List.of("-jar", System.getProperty("mcpJar")), options)).build();
        McpSyncClient result = McpClient.sync(new StdioClientTransport(parameters, McpJsonDefaults.getMapper()))
                .requestTimeout(Duration.ofSeconds(60)).build();
        result.initialize();
        return result;
    }

    private static List<String> concat(List<String> list, String... items) {
        List<String> result = new ArrayList<>(list);
        result.addAll(List.of(items));
        return result;
    }

    private Process startApplication(String... jvmOptions) throws IOException {
        List<String> command = concat(List.of(JAVA, "-XX:+IgnoreUnrecognizedVMOptions", "-XX:+AllowEnhancedClassRedefinition"), jvmOptions);
        command.addAll(List.of("--add-opens", "java.base/java.lang=ALL-UNNAMED",
                // JdkPlugin logs an error for each reload without them
                "--add-opens", "java.base/java.io=ALL-UNNAMED", "--add-opens", "java.desktop/java.beans=ALL-UNNAMED",
                "--add-opens", "java.desktop/com.sun.beans=ALL-UNNAMED",
                "-javaagent:" + System.getProperty("agentJar") + "=autoHotswap=true",
                "-cp", folder.getRoot() + File.pathSeparator + new File("target/test-classes").getAbsolutePath(),
                TestApplication.class.getName()));
        Process process = new ProcessBuilder(command).directory(folder.getRoot()).redirectErrorStream(true).start();
        BufferedReader reader = new BufferedReader(new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8));
        StringBuilder log = new StringBuilder();
        for (String line; (line = reader.readLine()) != null; ) {
            log.append(line).append('\n');
            if (line.equals("started")) {
                Thread drain = new Thread(() -> reader.lines().forEach(System.out::println), "application log");
                drain.setDaemon(true);
                drain.start();
                return process;
            }
        }
        throw new AssertionError("The application did not start:\n" + log);
    }

    private static void stop(Process process) throws InterruptedException {
        if (process != null) {
            process.destroyForcibly().waitFor();
        }
    }

    /** The application runs on the JVM of the test. */
    private static boolean enhancedRedefinition() {
        try {
            ManagementFactory.getPlatformMXBean(HotSpotDiagnosticMXBean.class).getVMOption("AllowEnhancedClassRedefinition");
            return true;
        } catch (IllegalArgumentException e) {
            return false;
        }
    }

    private void compileGreeting(String text) throws IOException {
        compile("Greeting", "public class Greeting { public static String text() { return \"" + text + "\"; } }");
    }

    private void compileSettings(String name) throws IOException {
        compile("Settings", "public class Settings { static String NAME = new String(\"" + name + "\"); }");
    }

    private void compile(String className, String code) throws IOException {
        Path source = folder.getRoot().toPath().resolve(className + ".java");
        Files.writeString(source, code);
        assertEquals(0, ToolProvider.getSystemJavaCompiler().run(null, null, null, source.toString()));
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> call(String tool, Map<String, Object> arguments) throws IOException {
        CallToolResult result = client.callTool(CallToolRequest.builder(tool).arguments(arguments).build());
        String text = text(result);
        assertFalse(text, Boolean.TRUE.equals(result.isError()));
        return McpJsonDefaults.getMapper().readValue(text, Map.class);
    }

    private void assertError(String tool, Map<String, Object> arguments, String message) {
        CallToolResult result = client.callTool(CallToolRequest.builder(tool).arguments(arguments).build());
        assertTrue(text(result), result.isError());
        assertTrue(text(result), text(result).contains(message));
    }

    private static String since(Map<String, Object> result) {
        return (String) result.get("nextSince");
    }

    private static String text(CallToolResult result) {
        return result.content().stream().map(content -> ((TextContent) content).text()).collect(Collectors.joining());
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> list(Object value) {
        return (List<Map<String, Object>>) value;
    }
}
