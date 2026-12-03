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
package org.hotswap.agent.plugin.jbossmodules;

import org.hotswap.agent.logging.AgentLogger;
import org.hotswap.agent.logging.AgentLogger.Level;

import java.io.File;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.LinkedHashSet;
import java.util.Set;

/**
 * A resource loader of extraClasspath that does not hide the classes and resources of the module when it fails.
 * <p>
 * The loaders of extraClasspath are asked before the loaders of the module. JBoss Modules turns an exception of a
 * resource loader into a ClassNotFoundException and does not ask the next loader, so a class file of extraClasspath
 * that cannot be read, e.g. for a missing permission, would make the class of the deployment missing too. The next
 * loader may have an older copy of the file than extraClasspath.
 */
public class ExtraClassPathResourceLoader implements InvocationHandler {

    private static final AgentLogger LOGGER = AgentLogger.getLogger(ExtraClassPathResourceLoader.class);

    private final Object resourceLoader;
    private final File root;
    private boolean warned;

    private ExtraClassPathResourceLoader(Object resourceLoader, File root) {
        this.resourceLoader = resourceLoader;
        this.root = root;
    }

    /**
     * @param resourceLoader an org.jboss.modules.ResourceLoader
     * @param root           the directory of extraClasspath the loader reads
     * @return a resource loader with the interfaces of the given one
     */
    public static Object wrap(Object resourceLoader, File root) {
        Set<Class<?>> interfaces = new LinkedHashSet<>();
        for (Class<?> clazz = resourceLoader.getClass(); clazz != null; clazz = clazz.getSuperclass()) {
            for (Class<?> anInterface : clazz.getInterfaces()) {
                interfaces.add(anInterface);
            }
        }
        return Proxy.newProxyInstance(resourceLoader.getClass().getClassLoader(),
                interfaces.toArray(new Class<?>[0]), new ExtraClassPathResourceLoader(resourceLoader, root));
    }

    @Override
    public Object invoke(Object proxy, Method method, Object[] args) throws Throwable {
        Object result;
        try {
            result = method.invoke(resourceLoader, args);
        } catch (InvocationTargetException e) {
            if ("getClassSpec".equals(method.getName()) && e.getCause() instanceof Exception) {
                logUnreadable(args[0], e.getCause());
                return null;
            }
            throw e.getCause();
        }
        // a resource is read only after it is returned
        if ("getResource".equals(method.getName()) && result != null && !new File(root, (String) args[0]).canRead()) {
            logUnreadable(args[0], "the file is not readable");
            return null;
        }
        return result;
    }

    // a directory that cannot be read at all fails for each of its files
    private void logUnreadable(Object name, Object cause) {
        LOGGER.log(warned ? Level.DEBUG : Level.WARNING,
                "Unable to read '{}' from extraClasspath '{}', the next resource loader is used: {}",
                name, root, cause);
        warned = true;
    }
}
