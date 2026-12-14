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

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;

import org.junit.After;
import org.junit.Assume;
import org.junit.BeforeClass;
import org.junit.Test;

/**
 * New instance fields of the existing instances are initialized by InstanceInitPlugin. Skipped on a JVM which does not
 * initialize them from the static fields $$ha$fld_init$&lt;name&gt;.
 */
public class InstanceInitTest {

    private App app;

    @BeforeClass
    public static void supported() throws Exception {
        try (App probe = new App(null, "class P { static P I = new P(); }")) {
            probe.load("P");
            probe.hotswap("class P { static P I = new P(); int x; static final int $$ha$fld_init$x = 7; }");
            Assume.assumeTrue("The JVM does not initialize new instance fields",
                    Integer.valueOf(7).equals(App.getField(probe.get("P", "I"), "x")));
        }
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

    @Test
    public void constantsAreStored() throws Exception {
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
    public void referencesAreStored() throws Exception {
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
        // not supported, JBR would store the class name
        assertNull(field("classObject"));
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
    public void otherInitializersAreLeftEmpty() throws Exception {
        app = new App(null, "class A { static A I = new A(); A() {} A(int x) {} }");
        app.load("A");
        app.hotswap("class A { static A I = new A(); int computed = Integer.parseInt(\"5\"); int different; String nul = null;"
                + " List<String> list = new ArrayList<>(); A() { different = 1; } A(int x) { different = 2; } }");
        assertEquals(0, field("computed"));
        assertEquals(0, field("different"));
        assertNull(field("nul"));
        assertNull(field("list"));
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
