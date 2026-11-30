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
package org.hotswap.agent.plugin.spring.core;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;
import java.util.WeakHashMap;

import org.hotswap.agent.logging.AgentLogger;
import org.springframework.beans.factory.BeanFactoryUtils;
import org.springframework.beans.factory.InitializingBean;
import org.springframework.beans.factory.support.DefaultListableBeanFactory;
import org.springframework.context.support.ApplicationObjectSupport;

/**
 * Support for Spring MVC mapping caches.
 */
public class ResetRequestMappingCaches {

    private static AgentLogger LOGGER = AgentLogger.getLogger(ResetRequestMappingCaches.class);

    // The handler mappings that were initialized. A reload may create the bean of a handler mapping again, while
    // the servlet keeps the one it was initialized with.
    private static final Set<Object> handlerMappings =
            Collections.synchronizedSet(Collections.newSetFromMap(new WeakHashMap<Object, Boolean>()));

    /**
     * Called by the handler mapping, see HandlerMethodMappingTransformer.
     */
    public static void register(Object handlerMapping) {
        handlerMappings.add(handlerMapping);
    }

    private static Class<?> getHandlerMethodMappingClassOrNull() {
        try {
            //This is probably a bad idea as Class.forName has lots of issues but this was easiest for now.
            return Class.forName("org.springframework.web.servlet.handler.AbstractHandlerMethodMapping");
        } catch (ClassNotFoundException e) {
            LOGGER.trace("HandlerMethodMapping class not found");
            return null;
        }
    }

    public static void reset(DefaultListableBeanFactory beanFactory) {

        Class<?> c = getHandlerMethodMappingClassOrNull();
        if (c == null)
            return;

        Set<Object> mappings = new LinkedHashSet<>(
                BeanFactoryUtils.beansOfTypeIncludingAncestors(beanFactory, c, true, false).values());
        synchronized (handlerMappings) {
            for (Object handlerMapping : handlerMappings) {
                if (isOfBeanFactory(handlerMapping, beanFactory)) {
                    mappings.add(handlerMapping);
                }
            }
        }
        if (mappings.isEmpty()) {
            LOGGER.trace("Spring: no HandlerMappings found");
        }
        try {
            for (Object am : mappings) {
                LOGGER.trace("Spring: clearing HandlerMapping for {}", am.getClass());
                try {
                    Field f = c.getDeclaredField("handlerMethods");
                    f.setAccessible(true);
                    ((Map<?,?>)f.get(am)).clear();
                    f = c.getDeclaredField("urlMap");
                    f.setAccessible(true);
                    ((Map<?,?>)f.get(am)).clear();
                    try {
                        f = c.getDeclaredField("nameMap");
                        f.setAccessible(true);
                        ((Map<?,?>)f.get(am)).clear();
                    } catch(NoSuchFieldException nsfe) {
                        LOGGER.trace("Probably using Spring 4.0 or below: {}", nsfe.getMessage());
                    }
                } catch(NoSuchFieldException nsfe) {
                    LOGGER.trace("Probably using Spring 4.2+", nsfe.getMessage());
                    Method m = c.getDeclaredMethod("getHandlerMethods", new Class[0]);
                    Class<?>[] parameterTypes = new Class[1];
                    parameterTypes[0] = Object.class;
                    Method u = c.getDeclaredMethod("unregisterMapping", parameterTypes);
                    Map<?,?> unmodifiableHandlerMethods = (Map<?,?>) m.invoke(am);
                    Object[] keys = unmodifiableHandlerMethods.keySet().toArray();
                    unmodifiableHandlerMethods = null;
                    for (Object key : keys) {
                        LOGGER.trace("Unregistering handler method {}", key);
                        u.invoke(am, key);
                    }
                }
                if (am instanceof InitializingBean) {
                    ((InitializingBean) am).afterPropertiesSet();
                }
            }
        } catch (Exception e) {
            LOGGER.error("Failed to clear HandlerMappings", e);
        }

    }

    private static boolean isOfBeanFactory(Object handlerMapping, DefaultListableBeanFactory beanFactory) {
        try {
            return handlerMapping instanceof ApplicationObjectSupport && ((ApplicationObjectSupport) handlerMapping)
                    .getApplicationContext().getAutowireCapableBeanFactory() == beanFactory;
        } catch (IllegalStateException e) {
            // without an application context, or the context is closed
            return false;
        }
    }

}
