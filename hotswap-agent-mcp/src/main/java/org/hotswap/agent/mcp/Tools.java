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
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import io.modelcontextprotocol.json.McpJsonMapper;
import io.modelcontextprotocol.server.McpServerFeatures.SyncToolSpecification;
import io.modelcontextprotocol.spec.McpSchema.CallToolResult;
import io.modelcontextprotocol.spec.McpSchema.Tool;
import io.modelcontextprotocol.spec.McpSchema.ToolAnnotations;

/**
 * The tools of the server.
 */
class Tools {

    static final String INSTRUCTIONS = """
            HotswapAgent reloads changed classes in a running JVM. To check a change without a restart:
            1. Before each compilation, call get_last_reload. If reloadInProgress, wait and call it again until idle. \
            Keep nextSince from the idle result.
            2. Edit and compile the classes to the directory the application runs from.
            3. Call wait_for_reload with since = nextSince. Check that the expected classes are REDEFINED, and read \
            the errors, the static fields which kept their old values (notReinitialized) and those computed from old values \
            of other fields (initializedFromPreviousValues).
            4. If omittedReloads is present, earlier results were lost. Verify the change in the application.
            Restart the application if a class is REJECTED or it needs a new value of such a static field.""";

    private static final long DEFAULT_TIMEOUT_SECONDS = 30;
    private static final long MAX_TIMEOUT_SECONDS = 300;

    private static final Map<String, Object> PID = Map.of("type", "integer", "minimum", 1, "description",
            "Process id from list_jvms. Specify it if there are multiple candidates or unresponsive JVMs.");

    private interface Handler {
        Object call(Map<String, Object> arguments) throws ToolException;
    }

    private final Agents agents;
    private final McpJsonMapper json;

    Tools(Agents agents, McpJsonMapper json) {
        this.agents = agents;
        this.json = json;
    }

    List<SyncToolSpecification> specifications() {
        return List.of(
                tool("list_jvms", "List the local JVMs which run HotswapAgent: pid, main class, working directory and agent"
                                + " version. The JVMs in unresponsive could not be inspected and may run it too.",
                        Map.of(), List.of(), arguments -> LocalJvm.list()),
                tool("get_last_reload", "Get the report of the last finished reload and nextSince, the value of since for"
                                + " wait_for_reload. If reloadInProgress, call again when idle before compiling.",
                        Map.of("pid", PID), List.of(), arguments -> agents.call(pid(arguments), 0, Tools::lastReload)),
                tool("wait_for_reload", "Call it after you compile a change. Waits until the reload is over and returns its"
                                + " report: classes REDEFINED or REJECTED by the JVM, static fields left with old values and"
                                + " errors of the framework plugins. A report can belong to an earlier change: if your classes"
                                + " are missing, call it again with since = nextSince. If omittedClasses is there, the list"
                                + " has the classes with problems first, use get_reloads to look for a class.",
                        Map.of("pid", PID,
                                "since", Map.of("type", "string", "description", "nextSince from get_last_reload called"
                                        + " before the compilation, or from the previous wait_for_reload."),
                                "timeout_seconds", Map.of("type", "integer", "minimum", 1, "maximum", MAX_TIMEOUT_SECONDS,
                                        "description", "How long to wait, " + DEFAULT_TIMEOUT_SECONDS + " by default.")),
                        List.of("since"), arguments -> {
                            String since = (String) arguments.get("since");
                            long timeout = arguments.get("timeout_seconds") instanceof Number number ? number.longValue()
                                    : DEFAULT_TIMEOUT_SECONDS;
                            return agents.call(pid(arguments), timeout, connection -> waitForReload(connection, since, timeout));
                        }),
                tool("get_reloads", "Get the reports of the finished reloads, the oldest first. The agent keeps the last 20.",
                        Map.of("pid", PID,
                                "since", Map.of("type", "string", "description", "nextSince of a previous result, to get only newer reloads."),
                                "class_name", Map.of("type", "string", "description", "List only the classes whose name contains this text.")),
                        List.of(), arguments -> agents.call(pid(arguments), 0, connection -> {
                            String since = (String) arguments.get("since");
                            long after = since != null ? id(connection, since) : 0;
                            List<?> reloads = (List<?>) connection.invoke("getReloads", after);
                            Map<String, Object> result = result(connection);
                            if (since != null) {
                                checkHistory(result, reloads, after);
                            }
                            result.put("reloads", Reports.shorten(reloads, (String) arguments.get("class_name")));
                            return result;
                        })),
                tool("get_plugins", "Get the initialized HotswapAgent plugins of each class loader.",
                        Map.of("pid", PID), List.of(), arguments -> agents.call(pid(arguments), 0, connection -> connection.attribute("Plugins"))),
                tool("get_configuration", "Get the effective hotswap-agent.properties of each class loader.",
                        Map.of("pid", PID), List.of(), arguments -> agents.call(pid(arguments), 0, connection -> connection.attribute("Configuration"))));
    }

    private static Object lastReload(AgentConnection connection) throws IOException, ToolException {
        long lastStarted;
        long finished;
        boolean inProgress;
        Object last;
        do {
            // A reload can start or finish between any two JMX reads.
            last = connection.attribute("LastReload");
            finished = last == null ? 0 : reportId(last);
            inProgress = (Boolean) connection.attribute("ReloadInProgress");
            lastStarted = (Long) connection.attribute("LastStartedReloadId");
        } while (lastStarted != finished + (inProgress ? 1 : 0));
        Map<String, Object> result = result(connection);
        result.put("nextSince", since(connection, lastStarted));
        result.put("reloadInProgress", inProgress);
        if (inProgress) {
            result.put("hint", "Wait until get_last_reload returns reloadInProgress=false before compiling. "
                    + "Changes can join the current reload, which this nextSince skips.");
        }
        if (last != null) {
            result.put("lastReload", Reports.shorten(List.of(last), null).get(0));
        }
        return result;
    }

    private static Object waitForReload(AgentConnection connection, String since, long timeoutSeconds) throws IOException, ToolException {
        long id = id(connection, since);
        Object first = connection.invoke("waitForReload", id, TimeUnit.SECONDS.toMillis(timeoutSeconds));
        Map<String, Object> result = result(connection);
        boolean inProgress = (Boolean) connection.attribute("ReloadInProgress");
        if (first == null) {
            result.put("nextSince", since);
            result.put("timedOut", true);
            result.put("reloadInProgress", inProgress);
            result.put("hint", inProgress ? "The reload is still running, call wait_for_reload again with the same since."
                    : "No reload finished. Either no loaded class changed, or nobody redefines the classes: the agent does"
                    + " it with autoHotswap=true, otherwise a debugger must. Classes not loaded yet need no reload. If none of it applies, look for errors of"
                    + " HotswapAgent in the log of the application.");
            return result;
        }
        // one compilation can cause more reloads
        List<?> reloads = (List<?>) connection.invoke("getReloads", id);
        checkHistory(result, reloads, id);
        long last = reportId(reloads.get(reloads.size() - 1));
        result.put("nextSince", since(connection, last));
        result.put("reloadInProgress", inProgress);
        if (reloads.stream().anyMatch(reload -> "TIMED_OUT".equals(((Map<?, ?>) reload).get("state")))) {
            // the agent adds late results to the same report
            result.put("hint", "A TIMED_OUT report is not complete, a redefinition or a command was still running. To see the"
                    + " late results of the classes, call get_reloads with since=" + since);
        }
        result.put("reloads", Reports.shorten(reloads, null));
        return result;
    }

    private static long reportId(Object report) {
        return ((Number) ((Map<?, ?>) report).get("id")).longValue();
    }

    private static void checkHistory(Map<String, Object> result, List<?> reloads, long after) {
        if (!reloads.isEmpty()) {
            long missing = reportId(reloads.get(0)) - after - 1;
            if (missing > 0) {
                result.put("omittedReloads", missing);
                result.put("warning", "Older reports have expired. Check the application log for missing results.");
            }
        }
    }

    private static Map<String, Object> result(AgentConnection connection) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("jvm", connection.target());
        return result;
    }

    /** The reload id and the JVM it belongs to, because the ids start again after a restart. */
    private static String since(AgentConnection connection, long id) throws IOException, ToolException {
        return id + "@" + connection.jvmStartTime();
    }

    private static long id(AgentConnection connection, String since) throws IOException, ToolException {
        if (!since.matches("\\d{1,18}@\\d+")) {
            throw new ToolException("since must be the nextSince of a previous result, not " + since);
        }
        int separator = since.indexOf('@');
        if (!since.substring(separator + 1).equals(String.valueOf(connection.jvmStartTime()))) {
            throw new ToolException("since=" + since + " is from another JVM. If the application was restarted, it runs the"
                    + " classes compiled before the restart. Call get_last_reload for a new nextSince");
        }
        return Long.parseLong(since.substring(0, separator));
    }

    private SyncToolSpecification tool(String name, String description, Map<String, Object> properties, List<String> required, Handler handler) {
        Map<String, Object> schema = Map.of("type", "object", "properties", properties, "required", required,
                "additionalProperties", false);
        Tool tool = Tool.builder(name, schema).description(description)
                .annotations(ToolAnnotations.builder().readOnlyHint(true).openWorldHint(false).build()).build();
        return new SyncToolSpecification(tool, (exchange, request) -> {
            try {
                Object result = handler.call(request.arguments() != null ? request.arguments() : Map.of());
                return CallToolResult.builder().addTextContent(json.writeValueAsString(result)).build();
            } catch (ToolException | IOException e) {
                return CallToolResult.builder().addTextContent(e.getMessage()).isError(true).build();
            }
        });
    }

    private static Long pid(Map<String, Object> arguments) {
        return arguments.get("pid") instanceof Number pid ? pid.longValue() : null;
    }
}
