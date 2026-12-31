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
package org.hotswap.agent.plugin.owb_jakarta.command;

import static org.junit.Assert.assertEquals;

import java.net.URI;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

import org.hotswap.agent.annotation.FileEvent;
import org.hotswap.agent.config.PluginManager;
import org.hotswap.agent.javassist.ClassPool;
import org.hotswap.agent.javassist.CtClass;
import org.hotswap.agent.javassist.CtField;
import org.hotswap.agent.javassist.CtMethod;
import org.hotswap.agent.plugin.owb_jakarta.BeanReloadStrategy;
import org.hotswap.agent.util.HotswapTransformer;
import org.hotswap.agent.watch.WatchFileEvent;
import org.junit.Test;

public class BeanClassRefreshCommandTest {

    /**
     * A class is redefined twice before its bean is reloaded, e.g. when autoHotswap sees two changes of the class file. The
     * second time it has the new signature already. Compared with that one, the bean was not reloaded.
     */
    @Test
    public void beanIsComparedWithSignatureBeforeFirstRedefinition() {
        Map<String, String> oldFullSignatures = new HashMap<>();
        Map<String, String> oldSignatures = new HashMap<>();

        BeanClassRefreshCommand.collectOldSignatures(Arrays.asList(newCommand(null, "old"), newCommand(null, "new")), oldFullSignatures,
                oldSignatures);

        assertEquals(Collections.singletonMap("test.Bean", "old full"), oldFullSignatures);
        assertEquals(Collections.singletonMap("test.Bean", "old by strategy"), oldSignatures);
    }

    /**
     * Both redefinitions are processed at once, the bean is reloaded one time.
     */
    @Test
    public void classRedefinedTwiceIsReloadedOnce() throws Exception {
        ClassLoader classLoader = newClassLoaderWithRecordingAgent();
        BeanClassRefreshCommand command = newCommand(classLoader, "old");
        command.merge(newCommand(classLoader, "new"));

        command.executeCommand();

        assertEquals(Collections.singletonList("test.Bean {test.Bean=old full} {test.Bean=old by strategy} CLASS_CHANGE"),
                getReloads(classLoader));
    }

    /**
     * The command of a new class file knows neither the signatures nor the reload strategy.
     */
    @Test
    public void redefinitionIsPreferredToNewClassFile() throws Exception {
        ClassLoader classLoader = newClassLoaderWithRecordingAgent();
        BeanClassRefreshCommand command = new BeanClassRefreshCommand(classLoader, "/archive", null, newClassFileEvent());
        command.merge(newCommand(classLoader, "old"));

        command.executeCommand();

        assertEquals(Collections.singletonList("test.Bean {test.Bean=old full} {test.Bean=old by strategy} CLASS_CHANGE"),
                getReloads(classLoader));
    }

    private static BeanClassRefreshCommand newCommand(ClassLoader classLoader, String version) {
        return new BeanClassRefreshCommand(classLoader, "test.Bean", version + " full", version + " proxy", version + " by strategy", null,
                BeanReloadStrategy.CLASS_CHANGE);
    }

    private static WatchFileEvent newClassFileEvent() {
        return new WatchFileEvent() {
            @Override
            public FileEvent getEventType() {
                return FileEvent.CREATE;
            }

            @Override
            public URI getURI() {
                return URI.create("file:/archive/test/Bean.class");
            }

            @Override
            public boolean isFile() {
                return true;
            }

            @Override
            public boolean isDirectory() {
                return false;
            }
        };
    }

    // The command calls the agent class in the class loader of the application. This one only records the calls.
    private static ClassLoader newClassLoaderWithRecordingAgent() throws Exception {
        ClassPool classPool = new ClassPool();
        classPool.appendSystemPath();
        Map<String, byte[]> classes = new HashMap<>();
        classes.put("test.Bean", classPool.makeClass("test.Bean").toBytecode());
        CtClass agent = classPool.makeClass(BeanClassRefreshAgent.class.getName());
        agent.addField(CtField.make("public static final java.util.List reloads = new java.util.ArrayList();", agent));
        agent.addMethod(CtMethod.make("public static void reloadBean("
                + "ClassLoader classLoader, String className, java.util.Map oldFullSignatures,"
                + " java.util.Map oldSignatures, String strategy, java.net.URL url) {"
                + " reloads.add(className + \" \" + oldFullSignatures + \" \" + oldSignatures + \" \" + strategy); }", agent));
        classes.put(agent.getName(), agent.toBytecode());
        CtClass proxyAgent = classPool.makeClass(ProxyRefreshAgent.class.getName());
        proxyAgent.addMethod(CtMethod.make(
                "public static void recreateProxy(ClassLoader classLoader, String className, String oldSignature) { }", proxyAgent));
        classes.put(proxyAgent.getName(), proxyAgent.toBytecode());
        return new RecordingClassLoader(classes);
    }

    private static Object getReloads(ClassLoader classLoader) throws Exception {
        return classLoader.loadClass(BeanClassRefreshAgent.class.getName()).getField("reloads").get(null);
    }

    private static class RecordingClassLoader extends ClassLoader {

        RecordingClassLoader(Map<String, byte[]> classes) {
            super(BeanClassRefreshCommandTest.class.getClassLoader());
            // otherwise HotswapAgent copies the real classes of the plugin to this class loader
            HotswapTransformer transformer = PluginManager.getInstance().getHotswapTransformer();
            List<Pattern> excluded = transformer.getExcludedClassLoaderPatterns();
            transformer.setExcludedClassLoaderPatterns(Collections.singletonList(Pattern.compile(Pattern.quote(getClass().getName()))));
            try {
                classes.forEach((name, bytes) -> defineClass(name, bytes, 0, bytes.length));
            } finally {
                transformer.setExcludedClassLoaderPatterns(excluded);
            }
        }

        @Override
        protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
            Class<?> loaded = findLoadedClass(name);
            return loaded != null ? loaded : super.loadClass(name, resolve);
        }
    }
}
