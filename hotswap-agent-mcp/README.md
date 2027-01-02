HotswapAgent MCP server
=======================

An [MCP](https://modelcontextprotocol.io) server which tells an AI coding agent how a reload ended: which classes
the JVM redefined or rejected, which static fields kept their old values and what failed in the framework plugins.
The coding agent can wait for the reload instead of reading the log or restarting the application.

It is a separate program, not a part of `hotswap-agent.jar`. It talks to the client over stdin and stdout, finds the
JVMs with the Attach API and reads the [HotswapAgent MXBean](../README.md#inspect-reloads-with-jmx). It sees only the
JVMs of the same user.

Like JConsole, it starts the local JMX management agent in the application. This opens a TCP port there, which accepts
only local connections and stays open until the application ends. For applications launched with
`jboss-modules`, the server starts local JMX only after `java.util.logging.manager` is set.
If the property is missing, retry after startup or use `--jmx-url` with an existing JMX endpoint.

### Setup

You need a JDK 17 or newer to run the server, and HotswapAgent 2.0.5 or newer in the application. The application can
run on an older Java.

Claude Code:

    claude mcp add hotswap-agent -- java -jar /path/to/hotswap-agent-mcp.jar

Clients configured with JSON:

    {
      "mcpServers": {
        "hotswap-agent": {
          "command": "java",
          "args": ["-jar", "/path/to/hotswap-agent-mcp.jar"]
        }
      }
    }

The server only reports reloads. Something must redefine the classes: run the agent with `autoHotswap=true`, or
let a debugger do it.

The server automatically selects a JVM only when exactly one runs HotswapAgent and all candidates could be
inspected. If Attach fails or times out while the process is still alive, `list_jvms` includes its pid in
`unresponsive`. Use the `pid` argument to choose a JVM explicitly, or set a default:

* `--pid <pid>`
* `--jmx-url <url>`, for a JVM the Attach API cannot reach, e.g. in a container. Example:
  `service:jmx:rmi:///jndi/rmi://localhost:9010/jmxrmi`. Authentication is not supported.

### Tools

* `list_jvms`: the JVMs running HotswapAgent with their pid, main class and working directory
* `get_last_reload`: the last report and `nextSince`, called before the compilation
* `wait_for_reload(since, timeout_seconds)`: waits until the reload is over and returns the reports
* `get_reloads(since, class_name)`: the last reports, at most 20, optionally only with the classes of that name
* `get_plugins`, `get_configuration`: the initialized plugins and the effective properties per class loader

Before each compilation, call `get_last_reload`. If `reloadInProgress` is true, wait and call it again until idle.
The returned `nextSince` skips the reload already in progress, even if a new edit joins it. Compile the change and
pass the idle result's `nextSince` as `since` to `wait_for_reload`. Check the expected classes and test the application.
After a restart, call `get_last_reload` again.

If the history no longer covers `since`, `wait_for_reload` and `get_reloads` return `omittedReloads`, the number
of expired reports. Check the application log for missing results.

A response lists up to 50 classes and 50 messages across all reports. Each limit is shared in rounds,
starting with the newest report and skipping reports with no more entries. Reports remain in chronological
order, with priority given to problems within each report. Each static field list shows up to 50 names.
Counts such as `omittedClasses`, `omittedMessages` and
`omittedNotReinitialized` indicate how many entries were left out. Use `get_reloads` with `class_name` to narrow
the class list.

### Troubleshooting on Java 17 and newer

The agent needs access to the internals of the JDK. Start the application with:

    --add-opens java.base/java.lang=ALL-UNNAMED
    --add-opens java.base/java.io=ALL-UNNAMED
    --add-opens java.desktop/java.beans=ALL-UNNAMED
    --add-opens java.desktop/com.sun.beans=ALL-UNNAMED

Without the first one `autoHotswap` does not reload anything and `wait_for_reload` times out. Without the others
`JdkPlugin` logs an error for each reload, e.g. `flushObjectStreamCaches() java.io.ObjectStreamClass$Caches not found`,
so every report is `FINISHED_WITH_ERRORS`.
