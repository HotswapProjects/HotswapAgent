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

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

import org.hotswap.agent.javassist.ClassPool;
import org.hotswap.agent.javassist.CtClass;
import org.hotswap.agent.javassist.CtField;
import org.hotswap.agent.javassist.CtMethod;
import org.hotswap.agent.javassist.LoaderClassPath;
import org.hotswap.agent.javassist.bytecode.AccessFlag;
import org.junit.Test;

/**
 * Initializers of new instance fields found by {@link InstanceInitPlugin}.
 */
public class InstanceInitPluginTest {

    @SuppressWarnings("unused")
    static class Constants {
        static int STATIC = 1;
        int i = 10;
        int minusOne = -1;
        int big = 100000;
        short s = 300;
        byte b = 7;
        char c = 'x';
        boolean z = true;
        long l = 5L;
        long bigLong = 1234567890123L;
        float f = 1.5f;
        double d = 2.5;
        String str = "abc";
        Integer boxedInt = 1000;
        Integer boxedZero = 0;
        Long boxedLong = 7L;
        Character boxedChar = 'y';
        Boolean boxedBoolean = true;
        Double boxedDouble = 0.5;
        int zero = 0;
        double negativeZero = -0.0;
        int parameter;
        Object object = "x";
        String nullString = null;
        int computed = compute();
        int conditional = STATIC > 0 ? 1 : 2;
        long widened = 3;
        Integer notBoxedByValueOf = new Integer(5);
        CharSequence chars = "cs";
        Number number = 7L;
        Comparable<Double> comparable = 0.5;
        Object boxedObject = 'q';
        Object shortObject = (short) 3;
        Thread.State state = Thread.State.NEW;
        Class<?> type = String.class;
        Class<?> primitiveType = int.class;
        Class<?> voidType = void.class;
        Class<?> arrayType = String[].class;
        Object classObject = String.class;
        Comparable<Thread.State> enumComparable = Thread.State.NEW;
        Object singleton = java.util.Collections.EMPTY_LIST;
        int[] array = {1};

        Constants(int parameter) {
            this.parameter = parameter;
        }

        Constants() {
            this(3);
        }

        static int compute() {
            return 4;
        }
    }

    @SuppressWarnings("unused")
    static class Constructors {
        int same = 1;
        int different;
        int reassigned = 5;

        Constructors() {
            different = 1;
            reassigned = 6;
        }

        Constructors(int x) {
            different = 2;
        }
    }

    @SuppressWarnings("unused")
    static class Branches {
        int conditional;
        int afterBranch;
        int inTry;
        int inLoop;
        int inBothBranches;
        int beforeReturn;

        Branches(boolean b, int n) {
            if (b) {
                conditional = 10;
            }
            afterBranch = 1;
            try {
                n = Integer.parseInt("1");
                inTry = 2;
            } catch (RuntimeException e) {
                // inTry is not assigned
            }
            for (int i = 0; i < n; i++) {
                inLoop = 3;
            }
            if (b) {
                inBothBranches = 4;
            } else {
                inBothBranches = 4;
            }
            if (n > 5) {
                return;
            }
            beforeReturn = 5;
        }
    }

    @SuppressWarnings("unused")
    static class Expressions {
        static int counter;
        int constant = 5;
        List<String> list = new ArrayList<>(Arrays.asList("a", "b"));
        int computed = compute();
        int sum = constant + 1;
        int id = ++counter;
        Object state = Thread.State.NEW;
        int[] array = {1, 2};
        Runnable lambda = () -> counter += 10;
        String text = "v" + constant;
        int conditional = counter > 0 ? 1 : 2;
        Object self = this;
        String nullString = null;
        int parameter;
        int different;
        int viaLocal;
        List<String> maybe;

        {
            int local = 3;
            viaLocal = local;
        }

        {
            if (counter > 100) {
                maybe = new ArrayList<>();
            }
        }

        Expressions(int parameter) {
            this.parameter = parameter;
            different = compute();
        }

        Expressions(String s) {
            different = compute() + 1;
        }

        Expressions() {
            this(1);
        }

        static int compute() {
            return 4;
        }
    }

    /**
     * Defines one class from the given bytecode.
     */
    private static class SingleClassLoader extends ClassLoader {
        SingleClassLoader() {
            super(InstanceInitPluginTest.class.getClassLoader());
        }

        Class<?> define(String name, byte[] bytecode) {
            return defineClass(name, bytecode, 0, bytecode.length);
        }
    }

    /**
     * The previous version of {@link Constants}.
     */
    @SuppressWarnings("unused")
    static class OldConstants {
        static int STATIC;
        int i;
        int l;
        String str;
        static int z;
        // reference to reference, the reference is copied if compatible
        String boxedInt;
        // primitive to reference and back
        int boxedDouble;
        String d;
    }

    private static CtClass ctClass(Class<?> clazz) throws Exception {
        ClassPool pool = new ClassPool(true);
        pool.appendClassPath(new LoaderClassPath(InstanceInitPluginTest.class.getClassLoader()));
        return pool.get(clazz.getName());
    }

    private static Set<String> instanceFields(CtClass ctClass) {
        Set<String> fields = new LinkedHashSet<>();
        for (CtField field : ctClass.getDeclaredFields()) {
            if ((field.getModifiers() & AccessFlag.STATIC) == 0) {
                fields.add(field.getName());
            }
        }
        return fields;
    }

    /**
     * @return the fields initialized by {@value InstanceInitPlugin#INIT_METHOD}, in the order of the code
     */
    private static List<String> initialized(CtClass ctClass) throws Exception {
        return new ArrayList<>(InstanceInitPlugin.initializers(ctClass, instanceFields(ctClass)).statements.keySet());
    }

    @Test
    public void constants() throws Exception {
        assertEquals(Arrays.asList("i", "minusOne", "big", "s", "b", "c", "z", "l", "bigLong", "f", "d", "str",
                "boxedInt", "boxedZero", "boxedLong", "boxedChar", "boxedBoolean", "boxedDouble", "negativeZero",
                "object", "computed", "conditional", "widened", "notBoxedByValueOf", "chars", "number", "comparable",
                "boxedObject", "shortObject", "state", "type", "primitiveType", "voidType", "arrayType", "classObject",
                "enumComparable", "singleton", "array"), initialized(ctClass(Constants.class)));
    }

    @Test
    public void constructors() throws Exception {
        assertEquals(Arrays.asList("same", "reassigned"), initialized(ctClass(Constructors.class)));
    }

    @Test
    public void assignmentOnEveryPath() throws Exception {
        assertEquals(Arrays.asList("afterBranch"), initialized(ctClass(Branches.class)));
    }

    @SuppressWarnings("unused")
    static class Receivers {
        Receivers peer;
        int x;
        int y = 1;
        long z;
        int w;

        Receivers(Receivers peer) {
            this.peer = peer;
            // the receiver is peer, not this
            this.peer.x = 37;
            z = 2L;
            // the receiver is the result of the call on this
            self().w = 3;
        }

        Receivers self() {
            return this;
        }
    }

    @Test
    public void receiverIsThis() throws Exception {
        assertEquals(Arrays.asList("y", "z"), initialized(ctClass(Receivers.class)));
    }

    static class Helper {
        final Object repo;

        Helper(Object repo) {
            this.repo = repo;
        }
    }

    @SuppressWarnings("unused")
    static class Dependencies {
        Object repo;
        Helper helper;
        Helper chained;
        Object cleared = null;
        Helper fromCleared;
        // repo is assigned later, the constructor reads null too
        Helper early = new Helper(this.repo);
        int a = 1;
        int b = a + 1;

        Dependencies(Object repo) {
            this.repo = repo;
            // repo is not initialized
            this.helper = new Helper(this.repo);
            // helper is not initialized
            this.chained = new Helper(this.helper);
            // null like in the constructor
            this.fromCleared = new Helper(this.cleared);
        }
    }

    @Test
    public void readOfFieldNotInitialized() throws Exception {
        assertEquals(Arrays.asList("early", "a", "b", "fromCleared"), initialized(ctClass(Dependencies.class)));
    }

    @SuppressWarnings("unused")
    static class Loops {
        static int counter;
        int x;
        int y = 2;

        Loops() {
            do {
                x = ++counter;
            } while (counter < 4);
        }
    }

    @Test
    public void assignmentInLoopIsNotUsed() throws Exception {
        assertEquals(Arrays.asList("y"), initialized(ctClass(Loops.class)));
    }

    @SuppressWarnings("unused")
    static class Finals {
        final Object x = new Object();
        int after = 17;
    }

    @Test
    public void finalFieldsAreNew() throws Exception {
        assertEquals(new LinkedHashSet<>(Arrays.asList("x", "after")),
                InstanceInitPlugin.newFields(ctClass(Finals.class), Object.class));
    }

    @SuppressWarnings("unused")
    static class OwnMethod {
        int x = 5;

        void $$ha$init(int a) {
        }
    }

    @SuppressWarnings("unused")
    static class OwnInitMethod {
        int x = 5;

        void $$ha$init() {
        }
    }

    /**
     * A method of the application with the same name is kept, the added one is replaced in each redefinition.
     */
    @Test
    public void ownMethodIsKept() throws Exception {
        CtClass ctClass = ctClass(OwnMethod.class);
        InstanceInitPlugin.patch(ctClass, Object.class);
        InstanceInitPlugin.patch(ctClass, Object.class);
        List<String> methods = new ArrayList<>();
        for (CtMethod method : ctClass.getDeclaredMethods(InstanceInitPlugin.INIT_METHOD)) {
            methods.add(method.getSignature() + ((method.getModifiers() & AccessFlag.SYNTHETIC) != 0 ? " synthetic" : ""));
        }
        methods.sort(null);
        assertEquals(Arrays.asList("()V synthetic", "(I)V"), methods);

        ctClass = ctClass(OwnInitMethod.class);
        InstanceInitPlugin.patch(ctClass, Object.class);
        assertEquals(1, ctClass.getDeclaredMethods(InstanceInitPlugin.INIT_METHOD).length);
        assertFalse(InstanceInitPlugin.addInitMethod(ctClass, instanceFields(ctClass)));
    }

    @Test
    public void newFields() throws Exception {
        Set<String> fields = InstanceInitPlugin.newFields(ctClass(Constants.class), OldConstants.class);
        assertFalse(fields.contains("i"));
        assertFalse(fields.contains("str"));
        assertFalse(fields.contains("boxedInt"));
        assertEquals(new LinkedHashSet<>(Arrays.asList("minusOne", "big", "s", "b", "c", "z", "l", "bigLong", "f", "d",
                "boxedZero", "boxedLong", "boxedChar", "boxedBoolean", "boxedDouble", "zero", "negativeZero",
                "object", "parameter", "nullString", "computed", "conditional", "widened", "notBoxedByValueOf",
                "chars", "number", "comparable", "boxedObject", "shortObject", "state", "type", "primitiveType",
                "voidType", "arrayType", "classObject", "enumComparable", "singleton", "array")), fields);
    }

    @Test
    public void initializers() throws Exception {
        CtClass ctClass = ctClass(Expressions.class);
        InstanceInitPlugin.Initializers initializers = InstanceInitPlugin.initializers(ctClass, instanceFields(ctClass));
        assertEquals(Arrays.asList("constant", "list", "computed", "sum", "id", "state", "array", "lambda", "text",
                "conditional", "self"), new ArrayList<>(initializers.statements.keySet()));
    }

    /**
     * The fields of an existing instance, emptied as DCEVM leaves them, get their values from {@value
     * InstanceInitPlugin#INIT_METHOD}.
     */
    @Test
    public void initMethod() throws Exception {
        Class<?> clazz = transform(Expressions.class);
        Method init = clazz.getDeclaredMethod(InstanceInitPlugin.INIT_METHOD);
        assertEquals(Modifier.PRIVATE, init.getModifiers() & (Modifier.PRIVATE | Modifier.STATIC));
        assertTrue(init.isSynthetic());
        init.setAccessible(true);

        Constructor<?> constructor = clazz.getDeclaredConstructor(int.class);
        constructor.setAccessible(true);
        Object instance = constructor.newInstance(7);
        assertEquals(1, get(clazz, null, "counter"));
        for (String name : Arrays.asList("constant", "list", "computed", "sum", "id", "state", "array", "lambda", "text",
                "conditional", "self", "parameter", "different", "viaLocal")) {
            empty(clazz.getDeclaredField(name), instance);
        }

        init.invoke(instance);

        assertEquals(5, get(clazz, instance, "constant"));
        assertEquals(Arrays.asList("a", "b"), get(clazz, instance, "list"));
        assertEquals(4, get(clazz, instance, "computed"));
        assertEquals(6, get(clazz, instance, "sum"));
        assertEquals(2, get(clazz, instance, "id"));
        assertEquals(2, get(clazz, null, "counter"));
        assertEquals(Thread.State.NEW, get(clazz, instance, "state"));
        assertArrayEquals(new int[]{1, 2}, (int[]) get(clazz, instance, "array"));
        assertNotNull(get(clazz, instance, "lambda"));
        assertEquals("v5", get(clazz, instance, "text"));
        assertEquals(1, get(clazz, instance, "conditional"));
        assertSame(instance, get(clazz, instance, "self"));
        // not initializers
        assertEquals(0, get(clazz, instance, "parameter"));
        assertEquals(0, get(clazz, instance, "different"));
        assertEquals(0, get(clazz, instance, "viaLocal"));
        assertNull(get(clazz, instance, "maybe"));
        assertNull(get(clazz, instance, "nullString"));
    }

    /**
     * The constants get the values a new instance gets, the same objects for the references.
     */
    @Test
    public void initMethodOfConstants() throws Exception {
        Class<?> clazz = transform(Constants.class);
        Constructor<?> constructor = clazz.getDeclaredConstructor();
        constructor.setAccessible(true);
        Object expected = constructor.newInstance();
        Object instance = constructor.newInstance();
        List<Field> fields = new ArrayList<>();
        for (Field field : clazz.getDeclaredFields()) {
            if (!Modifier.isStatic(field.getModifiers())) {
                empty(field, instance);
                fields.add(field);
            }
        }
        Method init = clazz.getDeclaredMethod(InstanceInitPlugin.INIT_METHOD);
        init.setAccessible(true);
        init.invoke(instance);
        for (Field field : fields) {
            Object value = field.get(instance);
            if (field.getName().equals("parameter")) {
                assertEquals(0, value);
            } else if (field.getType().isArray()) {
                assertArrayEquals((int[]) field.get(expected), (int[]) value);
            } else if (value instanceof String || value instanceof Enum || value instanceof Class
                    || field.getName().equals("singleton")) {
                assertSame(field.getName(), field.get(expected), value);
            } else {
                // a primitive or a box, cached by valueOf for small values only
                assertEquals(field.getName(), field.get(expected), value);
            }
        }
    }

    @SuppressWarnings("unused")
    static class Defaults {
        int i = 0;
        long l = 0L;
        float f = 0f;
        double d = 0.0;
        boolean z = false;
        char c = 0;
        String s = null;
        int parameter;

        Defaults(int parameter) {
            this.parameter = parameter;
        }
    }

    /**
     * No method for the fields assigned the default value, which they have anyway.
     */
    @Test
    public void noInitMethodForDefaults() throws Exception {
        CtClass ctClass = ctClass(Defaults.class);
        assertFalse(InstanceInitPlugin.addInitMethod(ctClass, instanceFields(ctClass)));
    }

    /**
     * @return a copy of the class with the method added for all its instance fields
     */
    private static Class<?> transform(Class<?> original) throws Exception {
        CtClass ctClass = ctClass(original);
        assertTrue(InstanceInitPlugin.addInitMethod(ctClass, instanceFields(ctClass)));
        // out of the plugin package, which the agent, if attached, copies to every new class loader
        String name = "instanceinit." + original.getSimpleName();
        ctClass.setName(name);
        return new SingleClassLoader().define(name, ctClass.toBytecode());
    }

    private static Object get(Class<?> clazz, Object instance, String name) throws Exception {
        Field field = clazz.getDeclaredField(name);
        field.setAccessible(true);
        return field.get(instance);
    }

    private static void empty(Field field, Object instance) throws Exception {
        field.setAccessible(true);
        Class<?> type = field.getType();
        if (type == boolean.class) {
            field.setBoolean(instance, false);
        } else if (type == char.class) {
            field.setChar(instance, (char) 0);
        } else if (type.isPrimitive()) {
            // widened to byte, short, int, long, float or double
            field.setByte(instance, (byte) 0);
        } else {
            field.set(instance, null);
        }
    }
}
