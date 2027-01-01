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
import static org.junit.Assert.assertNull;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;

import org.junit.Test;

public class ReportsTest {

    private final List<Object> classes = new ArrayList<>();

    @Test
    public void keepsProblemsOfLargeReload() {
        for (int i = 0; i < 300; i++) {
            classes.add(Map.of("className", "app.C" + i, "status", "REDEFINED"));
        }
        classes.add(Map.of("className", "app.Stale", "status", "REDEFINED", "staticFields", Map.of("notReinitialized", List.of("A"))));
        classes.add(Map.of("className", "app.Previous", "status", "REDEFINED",
                "staticFields", Map.of("notReinitialized", List.of(), "initializedFromPreviousValues", List.of("B"))));
        classes.add(Map.of("className", "app.Bad", "status", "REJECTED", "error", "x".repeat(5000)));

        Map<String, Object> report = shorten(null);
        assertEquals(303 - Reports.MAX_ITEMS, report.get("omittedClasses"));
        assertEquals("app.Stale", item(report, 0).get("className"));
        assertEquals("app.Previous", item(report, 1).get("className"));
        assertEquals("app.Bad", item(report, 2).get("className"));
        assertEquals(Reports.MAX_TEXT + 3, item(report, 2).get("error").toString().length());

        report = shorten("C299");
        assertEquals(List.of(classes.get(299)), report.get("classes"));
        assertNull(report.get("omittedClasses"));
    }

    @Test
    public void keepsAllRejectionsWhenEarlierReportsAreSmall() {
        List<Object> history = new ArrayList<>();
        for (int i = 1; i < 20; i++) {
            history.add(Map.of("id", i, "classes", List.of(Map.of("status", "REDEFINED"))));
        }
        List<?> rejected = Collections.nCopies(10, Map.of("status", "REJECTED"));
        history.add(Map.of("id", 20, "classes", rejected));

        List<Map<String, Object>> reports = Reports.shorten(history, null);
        assertEquals(1, reports.get(0).get("id"));
        assertEquals(20, reports.get(19).get("id"));
        assertEquals(rejected, reports.get(19).get("classes"));
        assertNull(reports.get(19).get("omittedClasses"));
    }

    @Test
    public void redistributesUnusedSpaceAfterFilteringIndependentlyOfMessages() {
        List<?> matches = Collections.nCopies(100, Map.of("className", "app.Match"));
        List<?> others = Collections.nCopies(100, Map.of("className", "app.Other"));
        List<?> history = List.of(Map.of("classes", matches), Map.of("classes", others, "messages", others));
        List<Map<String, Object>> reports = Reports.shorten(history, "Match");
        assertEquals(Reports.MAX_ITEMS, ((List<?>) reports.get(0).get("classes")).size());
        assertEquals(100 - Reports.MAX_ITEMS, reports.get(0).get("omittedClasses"));
        assertEquals(List.of(), reports.get(1).get("classes"));
        assertEquals(Reports.MAX_ITEMS, ((List<?>) reports.get(1).get("messages")).size());
    }

    @Test
    public void limitsItemsAcrossHistory() {
        List<String> names = Collections.nCopies(100, "field");
        Map<String, Object> entry = Map.of("staticFields", Map.of("notReinitialized", names));
        List<?> items = Collections.nCopies(10, entry);
        List<?> history = Collections.nCopies(20, Map.of("classes", items, "messages", items));
        List<Map<String, Object>> reports = Reports.shorten(history, null);
        for (String key : List.of("classes", "messages")) {
            assertEquals(2, ((List<?>) reports.get(0).get(key)).size());
            assertEquals(3, ((List<?>) reports.get(19).get(key)).size());
            assertEquals(Reports.MAX_ITEMS, reports.stream().mapToInt(r -> ((List<?>) r.get(key)).size()).sum());
        }
        Map<?, ?> fields = (Map<?, ?>) item(reports.get(0), 0).get("staticFields");
        assertEquals(Reports.MAX_ITEMS, ((List<?>) fields.get("notReinitialized")).size());
        assertEquals(100 - Reports.MAX_ITEMS, fields.get("omittedNotReinitialized"));
    }

    private Map<String, Object> shorten(String className) {
        return Reports.shorten(List.of(Map.of("id", 1L, "classes", classes, "messages", List.of())), className).get(0);
    }

    private static Map<?, ?> item(Map<String, Object> report, int index) {
        return (Map<?, ?>) ((List<?>) report.get("classes")).get(index);
    }
}
