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
import static org.junit.Assert.assertFalse;

import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;

import org.hotswap.agent.javassist.ClassPool;
import org.hotswap.agent.javassist.CtClass;
import org.hotswap.agent.javassist.CtField;
import org.hotswap.agent.javassist.LoaderClassPath;
import org.hotswap.agent.javassist.bytecode.AccessFlag;
import org.junit.Test;

/**
 * Initial values of new instance fields found by {@link InstanceInitPlugin}.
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
        // not supported: JBR would take the marker as a String
        Object classObject = String.class;
        Comparable<Thread.State> enumComparable = Thread.State.NEW;
        // not supported: not an enum constant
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
     * @return the initial values of the instance fields, by name: the marker descriptor and its constant
     */
    private static Map<String, String> initialValues(CtClass ctClass) throws Exception {
        Map<String, String> values = new HashMap<>();
        for (Map.Entry<String, InstanceInitPlugin.InitialValue> entry
                : InstanceInitPlugin.initialValues(ctClass, instanceFields(ctClass)).entrySet()) {
            values.put(entry.getKey(), entry.getValue().toString());
        }
        return values;
    }

    @Test
    public void constants() throws Exception {
        CtClass ctClass = ctClass(Constants.class);
        Map<String, String> expected = new HashMap<>();
        expected.put("i", "I=10");
        expected.put("minusOne", "I=-1");
        expected.put("big", "I=100000");
        expected.put("s", "S=300");
        expected.put("b", "B=7");
        expected.put("c", "C=" + (int) 'x');
        expected.put("z", "Z=1");
        expected.put("l", "J=5");
        expected.put("bigLong", "J=1234567890123");
        expected.put("f", "F=1.5");
        expected.put("d", "D=2.5");
        expected.put("str", "Ljava/lang/String;=abc");
        expected.put("boxedInt", "I=1000");
        expected.put("boxedZero", "I=0");
        expected.put("boxedLong", "J=7");
        expected.put("boxedChar", "C=" + (int) 'y');
        expected.put("boxedBoolean", "Z=1");
        expected.put("boxedDouble", "D=0.5");
        expected.put("zero", "I=0");
        expected.put("negativeZero", "D=-0.0");
        expected.put("object", "Ljava/lang/String;=x");
        expected.put("widened", "J=3");
        expected.put("chars", "Ljava/lang/String;=cs");
        expected.put("number", "J=7");
        expected.put("comparable", "D=0.5");
        expected.put("boxedObject", "C=" + (int) 'q');
        expected.put("shortObject", "S=3");
        expected.put("state", "Ljava/lang/String;=NEW");
        expected.put("type", "Ljava/lang/String;=java/lang/String");
        expected.put("primitiveType", "Ljava/lang/String;=int");
        expected.put("voidType", "Ljava/lang/String;=void");
        expected.put("arrayType", "Ljava/lang/String;=[Ljava/lang/String;");
        assertEquals(expected, initialValues(ctClass));
    }

    @Test
    public void constructors() throws Exception {
        CtClass ctClass = ctClass(Constructors.class);
        Map<String, String> expected = new HashMap<>();
        expected.put("same", "I=1");
        expected.put("reassigned", "I=5");
        assertEquals(expected, initialValues(ctClass));
    }

    @Test
    public void assignmentOnEveryPath() throws Exception {
        CtClass ctClass = ctClass(Branches.class);
        Map<String, String> expected = new HashMap<>();
        expected.put("afterBranch", "I=1");
        assertEquals(expected, initialValues(ctClass));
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
                "voidType", "arrayType", "classObject", "enumComparable", "singleton")), fields);
        assertFalse(fields.contains("array"));
    }

    @Test
    public void markers() throws Exception {
        CtClass ctClass = ctClass(Constants.class);
        InstanceInitPlugin.addMarkers(ctClass, InstanceInitPlugin.initialValues(ctClass, instanceFields(ctClass)));

        Map<String, String> markers = new HashMap<>();
        for (CtField field : ctClass.getDeclaredFields()) {
            if (field.getName().startsWith(InstanceInitPlugin.FIELD_INIT_PREFIX)) {
                assertEquals(AccessFlag.PRIVATE | AccessFlag.STATIC | AccessFlag.FINAL | AccessFlag.SYNTHETIC,
                        field.getFieldInfo2().getAccessFlags());
                markers.put(field.getName().substring(InstanceInitPlugin.FIELD_INIT_PREFIX.length()),
                        field.getSignature() + "=" + field.getConstantValue());
            }
        }
        Map<String, String> expected = new HashMap<>();
        expected.put("i", "I=10");
        expected.put("minusOne", "I=-1");
        expected.put("big", "I=100000");
        expected.put("s", "S=300");
        expected.put("b", "B=7");
        expected.put("c", "C=" + (int) 'x');
        expected.put("z", "Z=true");
        expected.put("l", "J=5");
        expected.put("bigLong", "J=1234567890123");
        expected.put("f", "F=1.5");
        expected.put("d", "D=2.5");
        expected.put("str", "Ljava/lang/String;=abc");
        expected.put("boxedInt", "I=1000");
        expected.put("boxedZero", "I=0");
        expected.put("boxedLong", "J=7");
        expected.put("boxedChar", "C=" + (int) 'y');
        expected.put("boxedBoolean", "Z=true");
        expected.put("boxedDouble", "D=0.5");
        expected.put("negativeZero", "D=-0.0");
        expected.put("widened", "J=3");
        expected.put("object", "Ljava/lang/String;=x");
        expected.put("chars", "Ljava/lang/String;=cs");
        expected.put("number", "J=7");
        expected.put("comparable", "D=0.5");
        expected.put("boxedObject", "C=" + (int) 'q');
        expected.put("shortObject", "S=3");
        expected.put("state", "Ljava/lang/String;=NEW");
        expected.put("type", "Ljava/lang/String;=java/lang/String");
        expected.put("primitiveType", "Ljava/lang/String;=int");
        expected.put("voidType", "Ljava/lang/String;=void");
        expected.put("arrayType", "Ljava/lang/String;=[Ljava/lang/String;");
        assertEquals(expected, markers);
    }
}
