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
package org.hotswap.agent.plugin.jvm;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.fail;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.hotswap.agent.javassist.ClassPool;
import org.hotswap.agent.javassist.CtClass;
import org.hotswap.agent.javassist.CtField;
import org.hotswap.agent.javassist.CtMethod;
import org.hotswap.agent.javassist.CtNewMethod;
import org.junit.Test;

public class InstanceInitCommandTest {

    static class Base {
        final List<String> calls = new ArrayList<>();

        @SuppressWarnings("unused")
        private void $$ha$init() {
            calls.add("Base");
        }
    }

    static class Middle extends Base {
        // no new fields
    }

    static class Derived extends Middle {
        boolean fail;

        @SuppressWarnings("unused")
        private void $$ha$init() {
            if (fail) {
                throw new IllegalStateException("failing initializer");
            }
            calls.add("Derived");
        }
    }

    static class Plain {
    }

    @Test
    public void superclassFirst() {
        Derived derived = new Derived();
        Base base = new Base();
        // the subclass first in the map
        Map<Class<?>, Object[]> instances = new LinkedHashMap<>();
        instances.put(Derived.class, new Object[] {derived});
        instances.put(Base.class, new Object[] {derived, base});

        InstanceInitCommand.initialize(Collections.singletonList(instances));

        assertEquals(Arrays.asList("Base", "Derived"), derived.calls);
        assertEquals(Arrays.asList("Base"), base.calls);
    }

    @Test
    public void failureOfOneInstance() {
        Derived failing = new Derived();
        failing.fail = true;
        Derived other = new Derived();
        Map<Class<?>, Object[]> instances = new LinkedHashMap<>();
        instances.put(Derived.class, new Object[] {failing, other});

        InstanceInitCommand.initialize(Collections.singletonList(instances));

        assertEquals(Arrays.asList(), failing.calls);
        assertEquals(Arrays.asList("Derived"), other.calls);
    }

    @Test
    public void classWithoutMethod() {
        Base base = new Base();
        Map<Class<?>, Object[]> instances = new LinkedHashMap<>();
        instances.put(Plain.class, new Object[] {new Plain()});
        instances.put(Base.class, new Object[] {base});

        InstanceInitCommand.initialize(Collections.singletonList(instances));

        assertEquals(Arrays.asList("Base"), base.calls);
    }

    /**
     * An instance updated by two redefinitions before the command runs is initialized once.
     */
    @Test
    public void instanceInTwoBatches() {
        Derived derived = new Derived();
        Base base = new Base();
        Map<Class<?>, Object[]> first = new LinkedHashMap<>();
        first.put(Base.class, new Object[] {derived, base});
        first.put(Derived.class, new Object[] {derived});
        Map<Class<?>, Object[]> second = new LinkedHashMap<>();
        second.put(Derived.class, new Object[] {derived});
        second.put(Base.class, new Object[] {base, derived});

        InstanceInitCommand.initialize(Arrays.asList(first, second));

        assertEquals(Arrays.asList("Base", "Derived"), derived.calls);
        assertEquals(Arrays.asList("Base"), base.calls);
    }

    /**
     * A class with a method referring to a missing class, e.g. an optional dependency. {@link
     * Class#getDeclaredMethod} would throw NoClassDefFoundError.
     */
    @Test
    public void missingClassInOtherMethod() throws Exception {
        ClassPool pool = new ClassPool(true);
        CtClass missing = pool.makeClass("instanceinit.Missing");
        CtClass ctClass = pool.makeClass("instanceinit.Optional");
        ctClass.addField(CtField.make("public int x;", ctClass));
        ctClass.addMethod(CtNewMethod.make(missing, "get", new CtClass[0], new CtClass[0], "return null;", ctClass));
        CtMethod init = CtNewMethod.make("private void $$ha$init() { x = 5; }", ctClass);
        ctClass.addMethod(init);
        byte[] bytecode = ctClass.toBytecode();
        Class<?> clazz = new ClassLoader(getClass().getClassLoader()) {
            Class<?> define() {
                return defineClass(ctClass.getName(), bytecode, 0, bytecode.length);
            }
        }.define();
        try {
            clazz.getDeclaredMethods();
            fail("the missing class is found");
        } catch (NoClassDefFoundError e) {
            // expected
        }
        Object optional = clazz.getDeclaredConstructor().newInstance();
        Base base = new Base();
        Map<Class<?>, Object[]> instances = new LinkedHashMap<>();
        instances.put(clazz, new Object[] {optional});
        instances.put(Base.class, new Object[] {base});

        InstanceInitCommand.initialize(Collections.singletonList(instances));

        assertEquals(5, clazz.getField("x").get(optional));
        assertEquals(Arrays.asList("Base"), base.calls);
    }
}
