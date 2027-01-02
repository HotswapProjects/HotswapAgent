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

import java.lang.reflect.Array;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import javax.management.openmbean.CompositeData;
import javax.management.openmbean.TabularData;

/**
 * Converts JMX open types to maps, lists and simple values. The fields are not listed here, so new ones of the agent
 * get to the client too.
 */
final class OpenTypes {

    private OpenTypes() {
    }

    static Object toJson(Object value) {
        if (value instanceof CompositeData data) {
            Map<String, Object> result = new LinkedHashMap<>();
            for (String key : data.getCompositeType().keySet()) {
                Object item = toJson(data.get(key));
                if (item != null) {
                    result.put(key, item);
                }
            }
            return result;
        }
        if (value instanceof TabularData table) {
            // a Map, see the rules of MXBean
            Map<String, Object> result = new LinkedHashMap<>();
            for (Object row : table.values()) {
                CompositeData entry = (CompositeData) row;
                result.put(String.valueOf(entry.get("key")), toJson(entry.get("value")));
            }
            return result;
        }
        if (value != null && value.getClass().isArray()) {
            List<Object> result = new ArrayList<>();
            for (int i = 0; i < Array.getLength(value); i++) {
                result.add(toJson(Array.get(value, i)));
            }
            return result;
        }
        return value;
    }
}
