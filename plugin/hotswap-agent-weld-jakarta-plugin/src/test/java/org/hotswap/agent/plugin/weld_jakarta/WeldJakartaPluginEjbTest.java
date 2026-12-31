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
package org.hotswap.agent.plugin.weld_jakarta;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.hotswap.agent.javassist.ClassPool;
import org.hotswap.agent.javassist.CtClass;
import org.hotswap.agent.javassist.CtMethod;
import org.hotswap.agent.util.ReflectionHelper;
import org.junit.Test;

public class WeldJakartaPluginEjbTest {

    @Test
    public void overloadIsNewPublicMethod() throws Exception {
        ClassPool classPool = new ClassPool();
        classPool.appendSystemPath();
        CtClass ctClass = classPool.get(TestEjb.class.getName());
        assertEquals(Collections.emptySet(), WeldJakartaPlugin.getNewPublicMethods(ctClass, TestEjb.class));

        ctClass.addMethod(CtMethod.make("public void save(Integer value) { }", ctClass));
        ctClass.addMethod(CtMethod.make("public String toString() { return null; }", ctClass));
        ctClass.addMethod(CtMethod.make("void internal() { }", ctClass));

        assertEquals(Collections.singleton("save(java.lang.Integer)"), WeldJakartaPlugin.getNewPublicMethods(ctClass, TestEjb.class));
    }

    @Test
    public void unusedInstancesAreRemoved() throws Exception {
        WeldJakartaPlugin plugin = new WeldJakartaPlugin();
        Object bean = new Object();
        List<Object> used = new ArrayList<>();
        for (int i = 0; i < 1000; i++) {
            Object instance = new TestEjb();
            plugin.registerComponentInstance(bean, instance);
            if (i % 100 == 0) {
                used.add(instance);
            }
        }
        for (int i = 0; i < 50 && countReferences(plugin, bean) > 100; i++) {
            System.gc();
            Thread.sleep(20);
            Object instance = new TestEjb();
            used.add(instance);
            plugin.registerComponentInstance(bean, instance);
        }

        assertTrue("references: " + countReferences(plugin, bean), countReferences(plugin, bean) <= 100);
        assertTrue(plugin.getComponentInstances(bean).containsAll(used));
    }

    private static int countReferences(WeldJakartaPlugin plugin, Object bean) {
        return ((Map<?, Set<?>>) ReflectionHelper.get(plugin, "componentInstances")).get(bean).size();
    }

    public static class TestEjb {

        public void save(String value) {
        }
    }
}
