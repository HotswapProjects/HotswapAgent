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
package org.hotswap.agent.plugin.weld_jakarta.command;

import java.util.Collections;
import java.util.List;

import org.hotswap.agent.config.PluginManager;
import org.hotswap.agent.logging.AgentLogger;
import org.hotswap.agent.plugin.weld_jakarta.WeldJakartaPlugin;
import org.hotswap.agent.util.PluginManagerInvoker;

/**
 * Access to the instances of EE components registered in the plugin of an application. Used in modules of WildFly and
 * Weld, each has its own copy of this class.
 */
public class ComponentInstanceRegistrar {

    private static final AgentLogger LOGGER = AgentLogger.getLogger(ComponentInstanceRegistrar.class);

    private ComponentInstanceRegistrar() {
    }

    /**
     * Called by WildFly after CDI injection of a component instance.
     *
     * @param bean     the bean of the component, null if it is not a bean
     * @param instance the instance
     */
    public static void register(Object bean, Object instance) {
        try {
            if (bean != null && instance != null) {
                ClassLoader appClassLoader = instance.getClass().getClassLoader();
                if (isPluginInitialized(appClassLoader)) {
                    PluginManagerInvoker.callPluginMethod(WeldJakartaPlugin.class, appClassLoader, "registerComponentInstance",
                            new Class[] { Object.class, Object.class }, new Object[] { bean, instance });
                }
            }
        } catch (RuntimeException e) {
            LOGGER.debug("Unable to register an instance of {}", e, bean);
        }
    }

    @SuppressWarnings("unchecked")
    static List<Object> getInstances(Object bean, ClassLoader appClassLoader) {
        if (!isPluginInitialized(appClassLoader)) {
            return Collections.emptyList();
        }
        List<Object> instances = (List<Object>) PluginManagerInvoker.callPluginMethod(WeldJakartaPlugin.class, appClassLoader,
                "getComponentInstances", new Class[] { Object.class }, new Object[] { bean });
        return instances != null ? instances : Collections.emptyList();
    }

    private static boolean isPluginInitialized(ClassLoader appClassLoader) {
        return appClassLoader != null
                && PluginManager.getInstance().isPluginInitialized(WeldJakartaPlugin.class.getName(), appClassLoader);
    }
}
