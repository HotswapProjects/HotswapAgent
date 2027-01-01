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
package org.hotswap.agent.plugin.resteasy;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Map.Entry;

import javax.servlet.ServletContext;
import javax.ws.rs.Path;
import javax.ws.rs.core.UriBuilder;

import org.hotswap.agent.command.MergeableCommand;
import org.hotswap.agent.logging.AgentLogger;
import org.jboss.resteasy.core.ResourceMethodRegistry;
import org.jboss.resteasy.core.registry.ClassExpression;
import org.jboss.resteasy.core.registry.RootClassNode;
import org.jboss.resteasy.core.registry.RootNode;
import org.jboss.resteasy.plugins.server.resourcefactory.POJOResourceFactory;
import org.jboss.resteasy.plugins.server.resourcefactory.SingletonResource;
import org.jboss.resteasy.plugins.server.servlet.ServletContainerDispatcher;
import org.jboss.resteasy.spi.Registry;
import org.jboss.resteasy.spi.ResourceFactory;
import org.jboss.resteasy.spi.metadata.ResourceLocator;
import org.jboss.resteasy.util.GetRestful;

/**
 * Resteasy registers methods based the class path. Since the redefined class
 * may be in a different path or the method we need to iterate over known
 * bounded methods, reconstruct the class/method path and remove each method.
 *
 * Since the class/method path declarations may have not changed, we use the
 * registry removeRegistrations method also.
 *
 * The "original" class, does not seem to do the above trick...
 *
 * @author alpapad@gmail.com
 */
public class RefreshRegistryCommand extends MergeableCommand {

    private static AgentLogger LOGGER = AgentLogger.getLogger(RefreshRegistryCommand.class);

    private static final String SPRING_RESOURCE_FACTORY = "org.jboss.resteasy.plugins.spring.SpringResourceFactory";

    private ClassLoader classLoader;

    private ServletContext context;

    private String className;

    private ServletContainerDispatcher servletContainerDispatcher;

    private Class<?> original;

    public void setupCmd(ClassLoader classLoader, Object context, Object servletContainerDispatcher, String className, Class<?> original) {
        this.classLoader = classLoader;
        this.context = (ServletContext) context;
        this.servletContainerDispatcher = (ServletContainerDispatcher) servletContainerDispatcher;
        this.className = className;
        this.original = original;
    }

    @Override
    public void executeCommand() {
        ClassLoader oldClassLoader = Thread.currentThread().getContextClassLoader();

        LOGGER.debug("Re-Loading class: {} , {} , {}", className, oldClassLoader, classLoader);

        Thread.currentThread().setContextClassLoader(classLoader);
        try {
            Registry registry = (Registry) context.getAttribute(Registry.class.getName());
            if (registry == null) {
                registry = servletContainerDispatcher.getDispatcher().getRegistry();
            }
            // Several classes redefined at once are reloaded by a command each, in their own threads. The registry is
            // not thread safe.
            synchronized (registry) {
                try {
                    reload(registry);
                } finally {
                    if (registry instanceof ResourceMethodRegistry) {
                        clearMatchCaches((ResourceMethodRegistry) registry);
                    }
                }
            }
        } catch (Exception e) {
            LOGGER.error("Could not reload rest class {}", e, className);
        } finally {
            Thread.currentThread().setContextClassLoader(oldClassLoader);
        }
    }

    private void reload(Registry registry) throws Exception {
        // Keep how the resource was created, e.g. as a Spring bean by resteasy-spring. Registered again as
        // a plain per-request resource, its dependencies would not be injected anymore.
        Map<String, List<ResourceFactory>> registrations = findResourceFactories(registry);

        Class<?> c = classLoader.loadClass(className);
        // without @Path anymore, removeRegistrations() would fail; its bindings are removed below
        boolean rootResource = GetRestful.isRootResource(c);

        //Does original actually represent the... original class????
        if (original != null && GetRestful.isRootResource(original)) {
            registry.removeRegistrations(original);
        }

        //Remove all matching registrations (between old and new class..)
        if (rootResource) {
            registry.removeRegistrations(c);
            for (String basePath : registrations.keySet()) {
                if (basePath != null) {
                    registry.removeRegistrations(c, basePath);
                }
            }
        }

        //Iterate over all known methods for this className
        if (registry instanceof ResourceMethodRegistry) {
            ResourceMethodRegistry rm = ResourceMethodRegistry.class.cast(registry);
            Map<String, ? extends List<?>> bounded = rm.getBounded();
            for (Entry<String, ? extends List<?>> e : bounded.entrySet()) {
                LOGGER.debug("Examining {}", e.getKey());
                for (Object invoker : e.getValue()) {
                    if (isRegisteredFor(invoker, getResourceLocator(invoker))) {
                        Method method = getMethod(invoker);
                        if (method != null) {
                            removeRegistration(rm, e.getKey(), method);
                        }
                    }
                }
            }
        }

        //Add the new resource
        if (!rootResource) {
            // e.g. its @Path was removed
            LOGGER.debug("{} is not a root resource anymore, it is not registered again", className);
            return;
        }
        if (registrations.isEmpty()) {
            registry.addPerRequestResource(c);
        }
        for (Entry<String, List<ResourceFactory>> entry : registrations.entrySet()) {
            register(registry, c, entry.getKey(), entry.getValue());
        }
    }

    private void register(Registry registry, Class<?> c, String basePath, List<ResourceFactory> factories) {
        for (ResourceFactory resourceFactory : factories) {
            if (resourceFactory instanceof POJOResourceFactory) {
                // A registered implementation can inherit @Path from the reloaded class or interface.
                Class<?> resourceClass = resourceFactory.getScannableClass();
                registry.addPerRequestResource(resourceClass.getName().equals(className) ? c : resourceClass, basePath);
            } else if (resourceFactory instanceof SingletonResource) {
                // the same instance, with the metadata of the redefined class (e.g. a new @Context field)
                LOGGER.debug("Registering the singleton {} again", className);
                Object singleton = resourceFactory.createResource(null, null, null);
                resourceFactory.unregistered();
                registry.addSingletonResource(singleton, basePath);
            } else {
                LOGGER.debug("Registering {} again with {}", className, resourceFactory);
                resourceFactory.unregistered();
                registry.addResourceFactory(resourceFactory, basePath);
            }
        }
    }

    // A factory can be registered under several prefixes, with one invoker for each method at each prefix.
    private Map<String, List<ResourceFactory>> findResourceFactories(Registry registry) {
        Map<String, List<ResourceFactory>> registrations = new LinkedHashMap<>();
        if (!(registry instanceof ResourceMethodRegistry)) {
            return registrations;
        }
        ResourceMethodRegistry rm = (ResourceMethodRegistry) registry;
        for (Entry<String, ? extends List<?>> entry : rm.getBounded().entrySet()) {
            for (Object invoker : entry.getValue()) {
                ResourceLocator locator = getResourceLocator(invoker);
                if (!isRegisteredFor(invoker, locator)) {
                    continue;
                }
                ResourceFactory factory = getResourceFactory(invoker);
                if (factory != null) {
                    String basePath = getBasePath(entry.getKey(), locator, factory);
                    List<ResourceFactory> factories = registrations.computeIfAbsent(basePath, key -> new ArrayList<>());
                    if (factories.stream().noneMatch(existing -> existing == factory)) {
                        factories.add(factory);
                    }
                }
            }
        }
        return registrations;
    }

    // Use the metadata saved at registration time. Annotations on the redefined class may already have changed.
    private static String getBasePath(String boundPath, ResourceLocator locator, ResourceFactory factory) {
        if (locator != null && locator.getFullpath() != null) {
            // RESTEasy appends the locator path with UriBuilder, which encodes e.g. spaces in the binding.
            String path = UriBuilder.fromPath(locator.getFullpath()).toTemplate();
            if (boundPath.equals(path)) {
                return null;
            }
            if (path.isEmpty()) {
                return boundPath.length() > 1 && boundPath.endsWith("/")
                        ? boundPath.substring(0, boundPath.length() - 1) : boundPath;
            }
            String suffix = path.startsWith("/") ? path : "/" + path;
            if (boundPath.endsWith(suffix)) {
                String prefix = boundPath.substring(0, boundPath.length() - suffix.length());
                return prefix.isEmpty() ? "/" : prefix;
            }
        }
        return getContext(factory);
    }

    // the context of a SpringResourceFactory of resteasy-spring or a subclass (the base path of a
    // ResteasyRegistration), else null
    private static String getContext(ResourceFactory resourceFactory) {
        boolean springResourceFactory = false;
        for (Class<?> c = resourceFactory.getClass(); c != null && !springResourceFactory; c = c.getSuperclass()) {
            springResourceFactory = c.getName().equals(SPRING_RESOURCE_FACTORY);
        }
        if (!springResourceFactory) {
            return null;
        }
        try {
            Method getContext = resourceFactory.getClass().getMethod("getContext");
            getContext.setAccessible(true);
            return (String) getContext.invoke(resourceFactory);
        } catch (Exception e) {
            LOGGER.debug("Unable to get the context of resource factory {}", e, resourceFactory);
            return null;
        }
    }

    // ResourceInvoker moved from core to spi in RESTEasy 4.
    private static Method getMethod(Object invoker) {
        try {
            return (Method) invoker.getClass().getMethod("getMethod").invoke(invoker);
        } catch (ReflectiveOperationException e) {
            LOGGER.debug("Unable to get the method of {}", e, invoker);
            return null;
        }
    }

    /**
     * Checks if the invoker was registered for the class: by the root resource class (with @Path) it was registered
     * for, as its methods may be declared by a superclass or inherited by a registered subclass, and a Spring bean
     * class may extend the class with @Path, else by the class declaring its method.
     */
    private boolean isRegisteredFor(Object invoker, ResourceLocator locator) {
        Class<?> registeredClass = locator == null || locator.getResourceClass() == null
                ? null : locator.getResourceClass().getClazz();
        if (registeredClass == null) {
            Method method = getMethod(invoker);
            return method != null && method.getDeclaringClass().getName().equals(className);
        }
        return registeredClass.getName().equals(className);
    }

    // Both resource methods and subresource locators keep their original metadata in the method field.
    private static ResourceLocator getResourceLocator(Object invoker) {
        try {
            for (Class<?> c = invoker.getClass(); c != null; c = c.getSuperclass()) {
                try {
                    Field field = c.getDeclaredField("method");
                    field.setAccessible(true);
                    return (ResourceLocator) field.get(invoker);
                } catch (NoSuchFieldException e) {
                    // try the superclass
                }
            }
        } catch (Exception e) {
            LOGGER.debug("Unable to get the resource metadata of {}", e, invoker);
        }
        return null;
    }

    private ResourceFactory getResourceFactory(Object invoker) {
        // ResourceMethodInvoker and ResourceLocatorInvoker keep it in the field "resource"
        for (Class<?> c = invoker.getClass(); c != null; c = c.getSuperclass()) {
            try {
                Field f = c.getDeclaredField("resource");
                f.setAccessible(true);
                Object value = f.get(invoker);
                return value instanceof ResourceFactory ? (ResourceFactory) value : null;
            } catch (NoSuchFieldException e) {
                // try the superclass
            } catch (Exception e) {
                LOGGER.debug("Unable to get the resource factory of {}", e, invoker);
                return null;
            }
        }
        return null;
    }

    @SuppressWarnings("unchecked")
    private <T> T get(ResourceMethodRegistry rm, String field) {
        try {
            return (T) getField(ResourceMethodRegistry.class, rm, field);
        } catch (NoSuchFieldException | RuntimeException | IllegalAccessException e) {
            LOGGER.error("Could not get field {}", e, field);
        }

        return null;
    }

    /**
     * RESTEasy caches which method matched a request and does not forget it with the registration of the method. The
     * cache is dropped only with the last resource of a class path, not if another class has the same @Path: a removed
     * method would still be called, and a changed one with the parameters it had before.
     */
    private void clearMatchCaches(ResourceMethodRegistry rm) {
        try {
            Field cache = RootNode.class.getDeclaredField("cache");
            cache.setAccessible(true);
            if (rm.isWiderMatching()) {
                clearMatchCache(cache, get(rm, "rootNode"));
            } else {
                Map<?, ?> bounded = (Map<?, ?>) getField(RootClassNode.class, get(rm, "root"), "bounded");
                for (Object expression : bounded.values()) {
                    clearMatchCache(cache, ((ClassExpression) expression).getRoot());
                }
            }
        } catch (NoSuchFieldException e) {
            // RESTEasy 3.11 has no match cache.
        } catch (Exception e) {
            LOGGER.debug("Unable to clear the match cache of {}", e, rm);
        }
    }

    private static void clearMatchCache(Field cache, RootNode rootNode) throws IllegalAccessException {
        ((Map<?, ?>) cache.get(rootNode)).clear();
    }

    private static Object getField(Class<?> declaringClass, Object object, String name) throws NoSuchFieldException, IllegalAccessException {
        Field field = declaringClass.getDeclaredField(name);
        field.setAccessible(true);
        return field.get(object);
    }

    private void removeRegistration(ResourceMethodRegistry rm, String path, Method method) {
        try {
            if (rm.isWiderMatching()) {
                RootNode rootNode = get(rm, "rootNode");
                rootNode.removeBinding(path, method);
            } else {
                // a resource method without @Path is bound to the path of its class
                Path methodPathAnnotation = method.getAnnotation(Path.class);
                String methodpath = methodPathAnnotation != null ? methodPathAnnotation.value() : "";
                // the method path ends the path, it may also appear in the path of the class
                String classExpression = path.endsWith(methodpath)
                        ? path.substring(0, path.length() - methodpath.length()) : path;
                if (classExpression.endsWith("/")) {
                    classExpression = classExpression.substring(0, classExpression.length() - 1);
                }
                RootClassNode root = get(rm, "root");
                root.removeBinding(classExpression, path, method);
            }
        } catch (Exception e) {
            LOGGER.error("Could not remove method registration from path {}, {}", e, path, method);
        }
    }

    @Override
    public int hashCode() {
        final int prime = 31;
        int result = 1;
        result = prime * result + ((classLoader == null) ? 0 : classLoader.hashCode());
        result = prime * result + ((className == null) ? 0 : className.hashCode());
        return result;
    }

    @Override
    public boolean equals(Object obj) {
        if (this == obj)
            return true;
        if (obj == null)
            return false;
        if (getClass() != obj.getClass())
            return false;
        RefreshRegistryCommand other = (RefreshRegistryCommand) obj;
        if (classLoader == null) {
            if (other.classLoader != null)
                return false;
        } else if (!classLoader.equals(other.classLoader))
            return false;
        if (className == null) {
            if (other.className != null)
                return false;
        } else if (!className.equals(other.className))
            return false;
        return true;
    }

    @Override
    public String toString() {
        return "RefreshRegistryCommand [classLoader=" + classLoader + ", className=" + className + "]";
    }
}