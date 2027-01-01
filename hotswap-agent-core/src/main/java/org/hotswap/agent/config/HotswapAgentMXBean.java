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
package org.hotswap.agent.config;

import java.util.List;
import java.util.Map;

import org.hotswap.agent.reload.ReloadReport;

/**
 * Management interface of the agent. JMX maps reports to CompositeData, maps to TabularData
 * and lists to arrays, so clients need no agent classes.
 */
public interface HotswapAgentMXBean {
    String getVersion();

    Map<String, List<String>> getPlugins();

    Map<String, Map<String, String>> getConfiguration();

    /** Snapshot of agent-wide overrides only, keyed by class pattern. */
    Map<String, String> getStaticFieldPolicies();

    /** Override the policy for future redefinitions in all class loaders. */
    void setStaticFieldPolicy(String classPattern, String mode);

    /** Remove the override for this exact pattern, leaving configured rules untouched. */
    void clearStaticFieldPolicy(String classPattern);

    ReloadReport getLastReload();

    /** Includes the current reload even when its report is not yet available. */
    long getLastStartedReloadId();

    List<ReloadReport> getReloads(long sinceId);

    boolean isReloadInProgress();

    /**
     * Wait for a finished report with a newer ID. To check a timed-out report for late class results,
     * read {@link #getReloads(long)} again with the report ID minus one.
     */
    ReloadReport waitForReload(long sinceId, long timeoutMillis) throws InterruptedException;
}
