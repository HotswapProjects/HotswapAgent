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

import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;
import java.util.regex.Pattern;

import org.hotswap.agent.logging.AgentLogger;

/** Static field rules for one class loader configuration or for the agent-wide JMX overrides. */
final class StaticFieldPolicy {
    private static final AgentLogger LOGGER = AgentLogger.getLogger(StaticFieldPolicy.class);
    // A duplicate pattern across configured lists uses the least destructive mode.
    private static final List<String> MODES = Arrays.asList("new", "changed", "all");
    private static final String PROPERTY = "classInit.staticFields";
    private static final String IDENTIFIER = "\\p{javaJavaIdentifierStart}\\p{javaJavaIdentifierPart}*+";
    private static final Pattern CLASS_PATTERN = Pattern.compile(
            "(?:" + IDENTIFIER + "\\.)*+(?:" + IDENTIFIER + "\\*?|\\*)");

    private final Map<String, String> rules = new HashMap<>();

    static StaticFieldPolicy configured(PluginConfiguration config) {
        StaticFieldPolicy policy = new StaticFieldPolicy();
        for (String mode : MODES) {
            String key = PROPERTY + "." + mode;
            String value = config.properties.getProperty(key);
            if (value == null) {
                continue;
            }
            for (String item : value.split(",")) {
                String pattern = item.trim();
                if (pattern.isEmpty()) {
                    continue;
                }
                if (!CLASS_PATTERN.matcher(pattern).matches()) {
                    LOGGER.warning("Ignoring invalid class pattern '{}' in {}", pattern, key);
                } else if (policy.rules.putIfAbsent(pattern, mode) != null) {
                    LOGGER.warning("Ignoring duplicate class pattern '{}' in {}", pattern, key);
                }
            }
        }
        return policy;
    }

    private static String validate(String pattern) {
        if (pattern == null || !CLASS_PATTERN.matcher(pattern.trim()).matches()) {
            throw new IllegalArgumentException("Expected a binary class name or a prefix followed by *");
        }
        return pattern.trim();
    }

    synchronized void set(String pattern, String mode) {
        String value = mode == null ? "" : mode.trim().toLowerCase(Locale.ROOT);
        if (!MODES.contains(value)) {
            throw new IllegalArgumentException("Expected new, changed or all");
        }
        rules.put(validate(pattern), value);
    }

    synchronized void clear(String pattern) {
        rules.remove(validate(pattern));
    }

    synchronized Map<String, String> snapshot() {
        return new TreeMap<>(rules);
    }

    synchronized String match(String className) {
        String exact = rules.get(className);
        if (exact != null) {
            return exact;
        }
        String mode = null;
        int longest = -1;
        for (Map.Entry<String, String> rule : rules.entrySet()) {
            String pattern = rule.getKey();
            int length = pattern.length() - 1;
            if (length > longest && pattern.endsWith("*") && className.regionMatches(0, pattern, 0, length)) {
                longest = length;
                mode = rule.getValue();
            }
        }
        return mode;
    }
}
