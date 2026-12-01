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
package org.hotswap.agent.util;

import java.lang.instrument.Instrumentation;
import java.lang.reflect.Field;
import java.util.Collections;
import java.util.Map;
import java.util.Set;

import org.hotswap.agent.config.PluginManager;
import org.hotswap.agent.logging.AgentLogger;

/**
 * Number of successful redefinitions of a class. The JVM counts them in a private field of java.lang.Class, whoever
 * redefines the class. A rejected redefinition is not counted. Reading it does not initialize the class.
 */
public class RedefinitionCounter {

    private static final AgentLogger LOGGER = AgentLogger.getLogger(RedefinitionCounter.class);

    public static final int UNKNOWN = -1;

    private static class Holder {
        static final Field FIELD = field();
    }

    /**
     * @return number of successful redefinitions or UNKNOWN if the JVM does not allow to read it
     */
    public static int get(Class<?> clazz) {
        try {
            return Holder.FIELD != null ? Holder.FIELD.getInt(clazz) : UNKNOWN;
        } catch (IllegalAccessException e) {
            return UNKNOWN;
        }
    }

    private static Field field() {
        try {
            Field field = Class.class.getDeclaredField("classRedefinedCount");
            try {
                field.setAccessible(true);
            } catch (RuntimeException e) {
                // InaccessibleObjectException, Java 9+
                openJavaLang();
                field.setAccessible(true);
            }
            return field;
        } catch (Exception | LinkageError e) {
            LOGGER.debug("Number of redefinitions of a class is not available.", e);
            return null;
        }
    }

    /**
     * Open java.lang to the module of the agent: instrumentation.redefineModule() by reflection, Java 8 does not have it.
     */
    private static void openJavaLang() throws Exception {
        Instrumentation instrumentation = PluginManager.getInstance().getInstrumentation();
        Class<?> module = Class.forName("java.lang.Module");
        Object base = Class.class.getMethod("getModule").invoke(Class.class);
        Object agent = Class.class.getMethod("getModule").invoke(RedefinitionCounter.class);
        Instrumentation.class.getMethod("redefineModule", module, Set.class, Map.class, Map.class, Set.class, Map.class)
                .invoke(instrumentation, base, Collections.emptySet(), Collections.emptyMap(),
                        Collections.singletonMap("java.lang", Collections.singleton(agent)),
                        Collections.emptySet(), Collections.emptyMap());
    }
}
