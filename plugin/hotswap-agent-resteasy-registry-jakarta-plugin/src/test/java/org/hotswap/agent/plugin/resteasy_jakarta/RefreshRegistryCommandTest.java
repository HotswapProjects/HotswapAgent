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
package org.hotswap.agent.plugin.resteasy_jakarta;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotSame;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.lang.reflect.Field;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import jakarta.servlet.ServletContext;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.Path;

import org.hotswap.agent.javassist.ClassPool;
import org.hotswap.agent.javassist.CtClass;
import org.hotswap.agent.javassist.LoaderClassPath;
import org.hotswap.agent.javassist.bytecode.AnnotationsAttribute;
import org.jboss.resteasy.spi.ResourceInvoker;
import org.jboss.resteasy.core.ResourceMethodRegistry;
import org.jboss.resteasy.mock.MockHttpRequest;
import org.jboss.resteasy.plugins.server.resourcefactory.POJOResourceFactory;
import org.jboss.resteasy.plugins.spring.SpringResourceFactory;
import org.jboss.resteasy.plugins.server.resourcefactory.SingletonResource;
import org.jboss.resteasy.spi.HttpRequest;
import org.jboss.resteasy.spi.HttpResponse;
import org.jboss.resteasy.spi.Registry;
import org.jboss.resteasy.spi.ResourceFactory;
import org.jboss.resteasy.spi.ResteasyProviderFactory;
import org.junit.Test;
import org.springframework.beans.factory.support.DefaultListableBeanFactory;

import resteasyjakartatest.BeanOfRemovedPathResource;
import resteasyjakartatest.RemovedPathResource;

public class RefreshRegistryCommandTest {

    @Path("/managed")
    public static class ManagedResource {
        @GET
        public String get() {
            return "managed";
        }
    }

    @Path("/plain")
    public static class PlainResource {
        @GET
        public String get() {
            return "plain";
        }
    }

    @Path("/singleton")
    public static class SingletonResourceClass {
        @GET
        public String get() {
            return "singleton";
        }
    }

    /**
     * Declares the resource methods of {@link InheritingResource}, without @Path itself.
     */
    public static class ResourceMethods {
        @GET
        public String get() {
            return "inherited";
        }
    }

    @Path("/inheriting")
    public static class InheritingResource extends ResourceMethods {
    }

    @Path("/base")
    public static class BaseResource {
        @GET
        public String get() {
            return "base";
        }
    }

    @Path("/sub")
    public static class SubResource extends BaseResource {
    }

    @Path("/context")
    public static class ContextResource {
        @GET
        public String get() {
            return "context";
        }
    }

    @Path("/bean")
    public static class ResourceOfBean {
        @GET
        public String get() {
            return "bean";
        }
    }

    /**
     * The class of a Spring bean, without @Path itself.
     */
    public static class BeanOfResource extends ResourceOfBean {
    }

    @Path("/api")
    public interface Api {
        @GET
        String get();
    }

    public static class ApiImpl implements Api {
        @Override
        public String get() {
            return "api";
        }
    }

    @Path("/twice")
    public static class TwiceResource {
        @GET
        public String get() {
            return "twice";
        }
    }

    @Path("/shared")
    public static class SharedPathResource {
        @GET
        @Path("/first")
        public String get() {
            return "first";
        }
    }

    @Path("/shared")
    public static class OtherSharedPathResource {
        @GET
        @Path("/second")
        public String get() {
            return "second";
        }
    }

    /**
     * Creates the resource another way than RESTEasy itself, as SpringResourceFactory of resteasy-spring.
     */
    public static class ManagedFactory implements ResourceFactory {
        private final Class<?> resourceClass;

        ManagedFactory(Class<?> resourceClass) {
            this.resourceClass = resourceClass;
        }

        @Override
        public Class<?> getScannableClass() {
            return resourceClass;
        }

        @Override
        public void registered(ResteasyProviderFactory factory) {
        }

        @Override
        public Object createResource(HttpRequest request, HttpResponse response, ResteasyProviderFactory factory) {
            try {
                return resourceClass.getDeclaredConstructor().newInstance();
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        }

        @Override
        public void requestFinished(HttpRequest request, HttpResponse response, Object resource) {
        }

        @Override
        public void unregistered() {
        }
    }

    /**
     * A resource created by another factory (e.g. as a Spring bean by resteasy-spring) must keep its factory,
     * otherwise its dependencies are not injected after the reload.
     */
    @Test
    public void keepResourceFactory() throws Exception {
        ResourceMethodRegistry registry = new ResourceMethodRegistry(ResteasyProviderFactory.newInstance());
        ResourceFactory factory = new ManagedFactory(ManagedResource.class);
        registry.addResourceFactory(factory);

        refresh(registry, ManagedResource.class);

        List<ResourceFactory> factories = resourceFactories(registry, "/managed");
        assertEquals(1, factories.size());
        assertSame(factory, factories.get(0));
    }

    /**
     * The resource methods may be declared by a superclass without @Path.
     */
    @Test
    public void keepResourceFactoryOfResourceWithInheritedMethods() throws Exception {
        ResourceMethodRegistry registry = new ResourceMethodRegistry(ResteasyProviderFactory.newInstance());
        ResourceFactory factory = new ManagedFactory(InheritingResource.class);
        registry.addResourceFactory(factory);

        refresh(registry, InheritingResource.class);

        List<ResourceFactory> factories = resourceFactories(registry, "/inheriting");
        assertEquals(1, factories.size());
        assertSame(factory, factories.get(0));
    }

    /**
     * A reloaded resource class does not get the factory of a registered subclass, which inherits its methods.
     */
    @Test
    public void keepResourceFactoriesOfResourceAndSubclass() throws Exception {
        ResourceMethodRegistry registry = new ResourceMethodRegistry(ResteasyProviderFactory.newInstance());
        ResourceFactory subFactory = new ManagedFactory(SubResource.class);
        ResourceFactory baseFactory = new ManagedFactory(BaseResource.class);
        registry.addResourceFactory(subFactory);
        registry.addResourceFactory(baseFactory);

        refresh(registry, BaseResource.class);

        List<ResourceFactory> baseFactories = resourceFactories(registry, "/base");
        assertEquals(1, baseFactories.size());
        assertSame(baseFactory, baseFactories.get(0));
        List<ResourceFactory> subFactories = resourceFactories(registry, "/sub");
        assertEquals(1, subFactories.size());
        assertSame(subFactory, subFactories.get(0));
    }

    /**
     * A singleton is registered again with the same instance, and with the metadata of the redefined class.
     */
    @Test
    public void singletonStaysTheSameInstance() throws Exception {
        ResourceMethodRegistry registry = new ResourceMethodRegistry(ResteasyProviderFactory.newInstance());
        SingletonResourceClass instance = new SingletonResourceClass();
        registry.addSingletonResource(instance);

        refresh(registry, SingletonResourceClass.class);

        List<ResourceFactory> factories = resourceFactories(registry, "/singleton");
        assertEquals(1, factories.size());
        assertTrue(factories.get(0) instanceof SingletonResource);
        assertSame(instance, factories.get(0).createResource(null, null, null));
    }

    /**
     * A SpringResourceFactory with a context (the base path of a ResteasyRegistration) is registered again under it.
     */
    @Test
    public void keepContextOfSpringResourceFactory() throws Exception {
        ResourceMethodRegistry registry = new ResourceMethodRegistry(ResteasyProviderFactory.newInstance());
        DefaultListableBeanFactory beanFactory = new DefaultListableBeanFactory();
        beanFactory.registerSingleton("contextResource", new ContextResource());
        SpringResourceFactory factory = new SpringResourceFactory("contextResource", beanFactory, ContextResource.class);
        factory.setContext("/v1");
        registry.addResourceFactory(factory, factory.getContext());

        refresh(registry, ContextResource.class);

        List<ResourceFactory> factories = resourceFactories(registry, "/v1/context");
        assertEquals(1, factories.size());
        assertSame(factory, factories.get(0));
        assertEquals(0, resourceFactories(registry, "/context").size());
    }

    /**
     * The class of a Spring bean may extend the resource class with @Path, RESTEasy registers it under that class.
     */
    @Test
    public void keepResourceFactoryOfSubclassBean() throws Exception {
        ResourceMethodRegistry registry = new ResourceMethodRegistry(ResteasyProviderFactory.newInstance());
        ResourceFactory factory = new ManagedFactory(BeanOfResource.class);
        registry.addResourceFactory(factory);

        refresh(registry, ResourceOfBean.class);

        List<ResourceFactory> factories = resourceFactories(registry, "/bean");
        assertEquals(1, factories.size());
        assertSame(factory, factories.get(0));
    }

    /**
     * A per-request resource implementing a reloaded @Path interface is registered again with its own class.
     */
    @Test
    public void implementationOfReloadedInterfaceStaysPerRequest() throws Exception {
        ResourceMethodRegistry registry = new ResourceMethodRegistry(ResteasyProviderFactory.newInstance());
        registry.addPerRequestResource(ApiImpl.class);

        refresh(registry, Api.class);

        List<ResourceFactory> factories = resourceFactories(registry, "/api");
        assertEquals(1, factories.size());
        assertTrue(factories.get(0) instanceof POJOResourceFactory);
        assertSame(ApiImpl.class, factories.get(0).getScannableClass());
    }

    /**
     * A class without @Path anymore is not registered again, and its old bindings are removed without an error, also
     * those of a Spring bean class extending it.
     */
    @Test
    public void classWithoutPathIsNotRegisteredAgain() throws Exception {
        ResourceMethodRegistry registry = new ResourceMethodRegistry(ResteasyProviderFactory.newInstance());
        registry.addResourceFactory(new ManagedFactory(BeanOfRemovedPathResource.class));
        assertEquals(1, resourceFactories(registry, "/removed").size());

        // the class as redefined without @Path
        ClassPool classPool = new ClassPool();
        classPool.appendClassPath(new LoaderClassPath(getClass().getClassLoader()));
        CtClass ctClass = classPool.get(RemovedPathResource.class.getName());
        ctClass.getClassFile().getAttributes().removeIf(attribute -> attribute instanceof AnnotationsAttribute);
        byte[] bytes = ctClass.toBytecode();
        ClassLoader redefined = new ClassLoader(getClass().getClassLoader()) {
            @Override
            protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
                if (name.equals(RemovedPathResource.class.getName())) {
                    synchronized (getClassLoadingLock(name)) {
                        Class<?> loaded = findLoadedClass(name);
                        return loaded != null ? loaded : defineClass(name, bytes, 0, bytes.length);
                    }
                }
                return super.loadClass(name, resolve);
            }
        };

        PrintStream out = System.out;
        ByteArrayOutputStream log = new ByteArrayOutputStream();
        System.setOut(new PrintStream(log, true));
        try {
            refresh(registry, redefined, RemovedPathResource.class.getName());
        } finally {
            System.setOut(out);
        }
        assertEquals(0, resourceFactories(registry, "/removed").size());
        assertFalse(log.toString(), log.toString().contains("Could not"));
    }

    /**
     * All the factories registered for the class are registered again.
     */
    @Test
    public void keepAllResourceFactories() throws Exception {
        ResourceMethodRegistry registry = new ResourceMethodRegistry(ResteasyProviderFactory.newInstance());
        ResourceFactory factory = new ManagedFactory(TwiceResource.class);
        registry.addResourceFactory(factory);
        registry.addPerRequestResource(TwiceResource.class);

        refresh(registry, TwiceResource.class);

        List<ResourceFactory> factories = resourceFactories(registry, "/twice");
        assertEquals(2, factories.size());
        assertTrue(factories.contains(factory));
        assertTrue(factories.get(0) instanceof POJOResourceFactory || factories.get(1) instanceof POJOResourceFactory);
    }

    @Path("")
    public static class EmptyPathResource {
        @GET
        public String root() {
            return "root";
        }

        @GET
        @Path("x")
        public String child() {
            return "x";
        }
    }

    @Path("with space")
    public static class EncodedResource {
        @GET
        public String get() {
            return "encoded";
        }
    }

    @Test
    public void keepBasePathOfEmptyAndEncodedPaths() throws Exception {
        for (boolean wider : new boolean[] { false, true }) {
            for (String base : new String[] { "/v1", "/", "/v1/" }) {
                for (Class<?> resource : new Class<?>[] { EmptyPathResource.class, EncodedResource.class }) {
                    ResourceMethodRegistry registry = new ResourceMethodRegistry(ResteasyProviderFactory.newInstance());
                    registry.setWiderMatching(wider);
                    registry.addPerRequestResource(resource, base);
                    Set<String> paths = new HashSet<>(registry.getBounded().keySet());
                    if (paths.remove("/v1/")) {
                        paths.add("/v1");
                    }
                    assertFalse(paths.isEmpty());
                    for (int i = 0; i < 2; i++) {
                        refresh(registry, resource);
                        assertEquals(paths, registry.getBounded().keySet());
                        for (String path : paths) {
                            assertEquals(path, 1, resourceFactories(registry, path).size());
                        }
                    }
                }
            }
        }
    }

    @Path("/plain")
    public static class VersionedResource {
        @GET
        @Path("/m")
        public String get() {
            return "m";
        }

        @GET
        @Path("other")
        public String other() {
            return "other";
        }
    }

    @Test
    public void keepEachBasePathOnceAcrossReloads() throws Exception {
        for (boolean wider : new boolean[] { false, true }) {
            ResourceMethodRegistry registry = new ResourceMethodRegistry(ResteasyProviderFactory.newInstance());
            registry.setWiderMatching(wider);
            registry.addPerRequestResource(VersionedResource.class, "/v1");
            registry.addPerRequestResource(VersionedResource.class, "/v2");

            refresh(registry, VersionedResource.class);
            refresh(registry, VersionedResource.class);

            for (String method : new String[] { "/plain/m", "/plain/other" }) {
                assertTrue(resourceFactories(registry, method).isEmpty());
                for (String base : new String[] { "/v1", "/v2" }) {
                    List<ResourceFactory> factories = resourceFactories(registry, base + method);
                    assertEquals(1, factories.size());
                    assertTrue(factories.get(0) instanceof POJOResourceFactory);
                }
            }
        }
    }

    @Test
    public void keepBasePathsOfSingletonAndManagedResource() throws Exception {
        ResourceMethodRegistry registry = new ResourceMethodRegistry(ResteasyProviderFactory.newInstance());
        SingletonResourceClass singleton = new SingletonResourceClass();
        registry.addSingletonResource(singleton, "/v1");
        ResourceFactory factory = new ManagedFactory(ManagedResource.class);
        registry.addResourceFactory(factory, "/v1");
        registry.addResourceFactory(factory, "/v2");

        refresh(registry, SingletonResourceClass.class);
        refresh(registry, ManagedResource.class);

        assertSame(singleton, resourceFactories(registry, "/v1/singleton").get(0).createResource(null, null, null));
        assertTrue(resourceFactories(registry, "/singleton").isEmpty());
        assertTrue(resourceFactories(registry, "/managed").isEmpty());
        for (String base : new String[] { "/v1", "/v2" }) {
            assertEquals(Collections.singletonList(factory), resourceFactories(registry, base + "/managed"));
        }
    }

    @Test
    public void perRequestResourceStaysPerRequest() throws Exception {
        ResourceMethodRegistry registry = new ResourceMethodRegistry(ResteasyProviderFactory.newInstance());
        registry.addPerRequestResource(PlainResource.class);

        refresh(registry, PlainResource.class);

        List<ResourceFactory> factories = resourceFactories(registry, "/plain");
        assertEquals(1, factories.size());
        assertTrue(factories.get(0) instanceof POJOResourceFactory);
    }

    /**
     * Classes redefined at once are reloaded by a command each, in their own threads. The registry is not thread safe: a
     * command failed with ConcurrentModificationException, and its resource was missing.
     */
    @Test
    public void resourcesReloadedAtOnceStayRegistered() throws Exception {
        Class<?>[] classes = { ManagedResource.class, PlainResource.class, SingletonResourceClass.class, BaseResource.class,
                ContextResource.class, TwiceResource.class };
        String[] paths = { "/managed", "/plain", "/singleton", "/base", "/context", "/twice" };
        ResourceMethodRegistry registry = new ResourceMethodRegistry(ResteasyProviderFactory.newInstance());
        for (Class<?> c : classes) {
            registry.addPerRequestResource(c);
        }

        // checked after each round, the next one would register a missing resource again
        List<String> missing = new ArrayList<>();
        CyclicBarrier barrier = new CyclicBarrier(classes.length, () -> {
            for (String path : paths) {
                try {
                    int count = resourceFactories(registry, path).size();
                    if (count != 1) {
                        missing.add(path + " registered " + count + " times");
                    }
                } catch (Exception e) {
                    missing.add(path + ": " + e);
                }
            }
        });
        ExecutorService executor = Executors.newFixedThreadPool(classes.length);
        try {
            List<Future<?>> futures = new ArrayList<>();
            for (Class<?> c : classes) {
                futures.add(executor.submit(() -> {
                    for (int i = 0; i < 200; i++) {
                        barrier.await(10, TimeUnit.SECONDS);
                        refresh(registry, c);
                    }
                    barrier.await(10, TimeUnit.SECONDS);
                    return null;
                }));
            }
            for (Future<?> future : futures) {
                future.get(60, TimeUnit.SECONDS);
            }
        } finally {
            executor.shutdownNow();
        }

        assertEquals(Collections.emptyList(), missing);
    }

    /**
     * RESTEasy caches the matched method of a request. The cache survives the removal of a resource if another class has
     * the same path.
     */
    @Test
    public void matchedMethodIsNotCachedAfterReload() throws Exception {
        for (boolean widerMatching : new boolean[] { false, true }) {
            ResourceMethodRegistry registry = new ResourceMethodRegistry(ResteasyProviderFactory.newInstance());
            registry.setWiderMatching(widerMatching);
            registry.addPerRequestResource(SharedPathResource.class);
            registry.addPerRequestResource(OtherSharedPathResource.class);
            ResourceInvoker old = registry.getResourceInvoker(MockHttpRequest.get("/shared/first"));
            assertSame(old, registry.getResourceInvoker(MockHttpRequest.get("/shared/first")));

            refresh(registry, SharedPathResource.class);

            ResourceInvoker reloaded = registry.getResourceInvoker(MockHttpRequest.get("/shared/first"));
            assertNotSame(old, reloaded);
            assertSame(registry.getBounded().get("/shared/first").get(0), reloaded);
        }
    }

    private static void refresh(Registry registry, Class<?> resourceClass) {
        refresh(registry, resourceClass.getClassLoader(), resourceClass.getName(), resourceClass);
    }

    // with the class loaded by the class loader, the original not known
    private static void refresh(Registry registry, ClassLoader classLoader, String className) {
        refresh(registry, classLoader, className, null);
    }

    private static void refresh(Registry registry, ClassLoader classLoader, String className, Class<?> original) {
        ServletContext context = (ServletContext) Proxy.newProxyInstance(RefreshRegistryCommandTest.class.getClassLoader(),
                new Class[]{ServletContext.class},
                (proxy, method, args) -> method.getName().equals("getAttribute") && Registry.class.getName().equals(args[0])
                        ? registry : null);
        RefreshRegistryCommand command = new RefreshRegistryCommand();
        command.setupCmd(classLoader, context, null, className, original);
        command.executeCommand();
    }

    // the resource factories of the methods bound to the path
    private static List<ResourceFactory> resourceFactories(ResourceMethodRegistry registry, String path)
            throws Exception {
        List<ResourceFactory> factories = new ArrayList<>();
        List<ResourceInvoker> invokers = registry.getBounded().get(path);
        if (invokers != null) {
            for (ResourceInvoker invoker : invokers) {
                Field field = invoker.getClass().getDeclaredField("resource");
                field.setAccessible(true);
                factories.add((ResourceFactory) field.get(invoker));
            }
        }
        return factories;
    }
}
