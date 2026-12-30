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

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;

/**
 * Shortens the reports. A full compilation redefines hundreds of classes, but the client needs mainly the problems.
 */
final class Reports {

    // of all reports in a result
    static final int MAX_ITEMS = 50;
    static final int MAX_TEXT = 1000;

    private Reports() {
    }

    /**
     * @param className only the classes whose name contains it, null for all
     */
    static List<Map<String, Object>> shorten(List<?> reports, String className) {
        int remaining = MAX_ITEMS;
        List<Map<String, Object>> result = new ArrayList<>();
        for (Object report : reports) {
            int limit = remaining / (reports.size() - result.size());
            remaining -= limit;
            result.add(shorten(map(report), className, limit));
        }
        return result;
    }

    private static Map<String, Object> shorten(Map<String, Object> report, String className, int limit) {
        Map<String, Object> result = new LinkedHashMap<>(report);
        List<Map<String, Object>> classes = items(report, "classes");
        if (className != null) {
            classes = classes.stream().filter(item -> String.valueOf(item.get("className")).contains(className)).toList();
        }
        put(result, "classes", "omittedClasses", classes, limit, item -> hasProblem(item) ? 0 : 1);
        put(result, "messages", "omittedMessages", items(report, "messages"), limit,
                item -> "ERROR".equals(item.get("level")) ? 0 : "WARNING".equals(item.get("level")) ? 1 : 2);
        return result;
    }

    /** Keep the items of the lowest order, the problems. */
    private static void put(Map<String, Object> report, String name, String omittedName, List<Map<String, Object>> items,
                            int limit, Function<Map<String, Object>, Integer> order) {
        List<Map<String, Object>> kept = items;
        if (items.size() > limit) {
            kept = items.stream().sorted(Comparator.comparing(order)).limit(limit).toList();
            report.put(omittedName, items.size() - limit);
        }
        report.put(name, kept.stream().map(Reports::shortenItem).toList());
    }

    private static boolean hasProblem(Map<String, Object> item) {
        return !"REDEFINED".equals(item.get("status"))
                || item.get("staticFields") instanceof Map<?, ?> fields
                && (notEmpty(fields.get("notReinitialized")) || notEmpty(fields.get("initializedFromPreviousValues")));
    }

    private static boolean notEmpty(Object value) {
        return value instanceof List<?> list && !list.isEmpty();
    }

    private static Map<String, Object> shortenItem(Map<String, Object> item) {
        Map<String, Object> result = new LinkedHashMap<>(item);
        result.replaceAll((key, value) -> value instanceof String text && text.length() > MAX_TEXT
                ? text.substring(0, MAX_TEXT) + "..." : value);
        if (item.get("staticFields") instanceof Map<?, ?> fields) {
            Map<String, Object> bounded = new LinkedHashMap<>();
            fields.forEach((key, value) -> {
                String name = key.toString();
                if (value instanceof List<?> list && list.size() > MAX_ITEMS) {
                    bounded.put(name, list.subList(0, MAX_ITEMS));
                    bounded.put("omitted" + Character.toUpperCase(name.charAt(0)) + name.substring(1), list.size() - MAX_ITEMS);
                } else {
                    bounded.put(name, value);
                }
            });
            result.put("staticFields", bounded);
        }
        return result;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> map(Object value) {
        return (Map<String, Object>) value;
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> items(Map<String, Object> report, String name) {
        return report.get(name) instanceof List<?> list ? (List<Map<String, Object>>) list : List.of();
    }
}
