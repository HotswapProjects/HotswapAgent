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
package org.hotswap.agent.plugin.jvm.classinit;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotSame;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import com.jetbrains.Extensions;
import com.jetbrains.JBR;
import org.junit.After;
import org.junit.Assume;
import org.junit.BeforeClass;
import org.junit.Test;

/**
 * New instance fields of the existing instances are initialized by InstanceInitPlugin. Skipped on a JVM which does not
 * report the instances to initialize by $$ha$init.
 */
public class InstanceInitTest {

    private App app;

    @BeforeClass
    public static void supported() {
        Assume.assumeTrue("The JVM does not report the instances to initialize",
                JBR.isAvailable() && JBR.isExtensionSupported(Extensions.HOTSWAP_INSTANCE_INIT));
    }

    @After
    public void close() throws Exception {
        if (app != null) {
            app.close();
        }
    }

    private Object instance() throws Exception {
        return app.get("A", "I");
    }

    private Object field(String name) throws Exception {
        return App.getField(instance(), name);
    }

    // field of the superclass
    private static Object inherited(Object instance, String name) throws Exception {
        java.lang.reflect.Field f = instance.getClass().getSuperclass().getDeclaredField(name);
        f.setAccessible(true);
        return f.get(instance);
    }

    @Test
    public void constantsAreInitialized() throws Exception {
        app = new App(null, "class A { static A I = new A(); int a = 1; }");
        app.load("A");
        Object instance = instance();
        java.lang.reflect.Field a = instance.getClass().getDeclaredField("a");
        a.setAccessible(true);
        a.set(instance, 9);
        app.hotswap("class A { static A I = new A(); int a = 1; int i = 42; long l = 1234567890123L; float f = 1.5f;"
                + " double d = -2.5; boolean z = true; char c = 'x'; byte b = -3; short s = 300; String str = \"abc\";"
                + " Integer boxed = 1000; Long boxedLong = 5L; Character boxedChar = 'y'; Boolean boxedBoolean = true;"
                + " Integer boxedZero = 0; }");
        assertSame(instance, instance());
        assertEquals(9, field("a"));
        assertEquals(42, field("i"));
        assertEquals(1234567890123L, field("l"));
        assertEquals(1.5f, field("f"));
        assertEquals(-2.5, field("d"));
        assertEquals(true, field("z"));
        assertEquals('x', field("c"));
        assertEquals((byte) -3, field("b"));
        assertEquals((short) 300, field("s"));
        assertEquals("abc", field("str"));
        assertSame("abc", field("str"));
        assertEquals(1000, field("boxed"));
        assertSame(Long.valueOf(5L), field("boxedLong"));
        assertSame(Character.valueOf('y'), field("boxedChar"));
        assertSame(Boolean.TRUE, field("boxedBoolean"));
        assertSame(Integer.valueOf(0), field("boxedZero"));
    }

    @Test
    public void referencesAreInitialized() throws Exception {
        app = new App(null, "class A { static A I = new A(); }", "enum E { X, Y }");
        app.load("A");
        Object y = app.get("E", "Y");
        // E is redefined together with A, N is a new class
        app.hotswap("class A { static A I = new A(); Object o = \"abc\"; CharSequence cs = \"cs\"; Number n = 7L;"
                + " Comparable<Double> cmp = 0.5; Object ch = 'q'; E e = E.Y; N n2 = N.B; Thread.State state = Thread.State.BLOCKED;"
                + " Class<?> type = String.class; Class<?> self = A.class; Class<?> prim = int.class;"
                + " Class<?> arr = String[].class; Object classObject = String.class; }",
                "enum E { X, Y }", "enum N { A, B }");
        assertSame("abc", field("o"));
        assertSame("cs", field("cs"));
        assertSame(Long.valueOf(7L), field("n"));
        assertEquals(0.5, field("cmp"));
        assertSame(Character.valueOf('q'), field("ch"));
        assertSame(y, field("e"));
        assertSame(app.get("N", "B"), field("n2"));
        assertSame(Thread.State.BLOCKED, field("state"));
        assertSame(String.class, field("type"));
        assertSame(app.load("A"), field("self"));
        assertSame(int.class, field("prim"));
        assertSame(String[].class, field("arr"));
        assertSame(String.class, field("classObject"));
    }

    @Test
    public void finalFieldIsInitialized() throws Exception {
        app = new App(null, "class A { static A I = new A(); }");
        app.load("A");
        app.hotswap("class A { static A I = new A(); final List<String> x = new ArrayList<>(); final int i = Integer.parseInt(\"5\");"
                + " int after = 17; }");
        // JBR allows $$ha$init to write a final field
        assertEquals(new ArrayList<>(), field("x"));
        assertEquals(5, field("i"));
        assertEquals(17, field("after"));
    }

    @Test
    public void readOfFieldNotInitialized() throws Exception {
        app = new App(null, "class A { static A I = new A(\"repo\"); A(Object repo) {} }",
                "class H { Object repo; H(Object repo) { this.repo = repo; } }");
        app.load("A");
        app.hotswap("class A { static A I = new A(\"repo\"); Object repo; H helper; H other = new H(\"other\");"
                + " A(Object repo) { this.repo = repo; this.helper = new H(this.repo); } }",
                "class H { Object repo; H(Object repo) { this.repo = repo; } }");
        // the parameter is not known, the helper would hold null
        assertNull(field("repo"));
        assertNull(field("helper"));
        assertEquals("other", App.getField(field("other"), "repo"));
    }

    @Test
    public void changedTypeIsInitialized() throws Exception {
        app = new App(null, "class A { static A I = new A(); int t = 1; }");
        app.load("A");
        app.hotswap("class A { static A I = new A(); long t = 5L; }");
        assertEquals(5L, field("t"));
    }

    @Test
    public void changedReferenceTypeIsNotInitialized() throws Exception {
        app = new App(null, "class A { static A I = new A(); String value = \"abc\"; int t = 1; }");
        app.load("A");
        app.hotswap("class A { static A I = new A(); Integer value = 7; Integer t = 2; }");
        // the reference is copied if it is compatible with the new type, otherwise it is null
        assertNull(field("value"));
        // primitive to reference is a new field
        assertEquals(2, field("t"));
    }

    @Test
    public void conditionalAssignmentIsNotUsed() throws Exception {
        app = new App(null, "class A { static A I = new A(false); A(boolean b) {} }");
        app.load("A");
        app.hotswap("class A { static A I = new A(false); int x; int y; A(boolean b) { if (b) x = 10; y = 5; } }");
        assertEquals(0, field("x"));
        assertEquals(5, field("y"));
    }

    @Test
    public void initializersOfAllConstructors() throws Exception {
        app = new App(null, "class A { static A I = new A(); A() {} A(int x) {} }");
        app.load("A");
        app.hotswap("class A { static A I = new A(); int computed = Integer.parseInt(\"5\"); int different; String nul = null;"
                + " List<String> list = new ArrayList<>(); A() { different = 1; } A(int x) { different = 2; } }");
        assertEquals(5, field("computed"));
        assertEquals(0, field("different"));
        assertNull(field("nul"));
        assertEquals(new ArrayList<>(), field("list"));
    }

    @Test
    public void expressionsAreInitialized() throws Exception {
        app = new App(null, "class A { static int counter; static A I = new A(); static A J = new A(); }");
        app.load("A");
        Object j = app.get("A", "J");
        app.hotswap("class A { static int counter; static A I = new A(); static A J = new A(); int constant = 3;"
                + " List<String> list = new ArrayList<>(Arrays.asList(\"a\")); int sum = constant + 1; int id = ++counter;"
                + " int[] array = {1, 2}; A self = this; }");
        assertEquals(3, field("constant"));
        assertEquals(Arrays.asList("a"), field("list"));
        assertEquals(4, field("sum"));
        assertArrayEquals(new int[] {1, 2}, (int[]) field("array"));
        assertSame(instance(), field("self"));
        // each instance once
        Object id = field("id");
        Object otherId = App.getField(j, "id");
        assertEquals(2, app.get("A", "counter"));
        assertEquals(3, (Integer) id + (Integer) otherId);
        // distinct objects
        assertNotSame(field("list"), App.getField(j, "list"));
    }

    @Test
    public void superclassIsInitializedFirst() throws Exception {
        app = new App(null, "class A { }", "class B extends A { static B I = new B(); }");
        app.load("B");
        Object b = app.get("B", "I");
        app.hotswap("class A { int base = Integer.parseInt(\"5\"); }",
                "class B extends A { static B I = new B(); int twice = base * 2; }");
        assertEquals(5, inherited(b, "base"));
        assertEquals(10, App.getField(b, "twice"));
    }

    @Test
    public void implicitlyRedefinedSubclassIsNotInitializedAgain() throws Exception {
        app = new App(null, "class A { }", "class B extends A { static B I = new B(); }");
        app.load("B");
        Object b = app.get("B", "I");
        app.hotswap("class B extends A { static B I = new B(); List<String> list = new ArrayList<>(); }");
        @SuppressWarnings("unchecked")
        List<String> list = (List<String>) App.getField(b, "list");
        list.add("data");
        // B is redefined only because of A, it still declares $$ha$init of the first redefinition
        app.hotswap("class A { int a = Integer.parseInt(\"1\"); }");
        assertEquals(1, inherited(b, "a"));
        assertSame(list, App.getField(b, "list"));
        assertEquals(Arrays.asList("data"), list);
    }

    @Test
    public void secondRedefinition() throws Exception {
        app = new App(null, "class A { static A I = new A(); }");
        app.load("A");
        app.hotswap("class A { static A I = new A(); int first = 1; }");
        assertEquals(1, field("first"));
        app.hotswap("class A { static A I = new A(); int first = 1; String second = \"two\"; }");
        assertEquals(1, field("first"));
        assertEquals("two", field("second"));
        app.hotswap("class A { static A I = new A(); int first = 1; String second = \"two\"; int third; }");
        assertEquals("two", field("second"));
        assertEquals(0, field("third"));
    }

    @Test
    public void enumConstantsAreInitialized() throws Exception {
        app = new App(null, "enum E { X, Y; }");
        app.load("E");
        app.hotswap("enum E { X, Y; int value = 3; String label = \"l\"; }");
        Object x = app.get("E", "X");
        assertEquals(3, App.getField(x, "value"));
        assertEquals("l", App.getField(x, "label"));
    }
}
