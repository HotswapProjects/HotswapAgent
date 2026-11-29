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
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNotSame;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.lang.instrument.ClassDefinition;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.hotswap.agent.config.PluginManager;
import org.hotswap.agent.javassist.bytecode.ClassFile;
import org.hotswap.agent.plugin.jvm.ClassInitPlugin;
import org.hotswap.agent.util.test.WaitHelper;
import org.junit.After;
import org.junit.Test;

/**
 * classInit.staticFields=new, the default.
 */
public class StaticFieldsNewTest {

    private App app;

    private void start(String source) throws Exception {
        app = new App(null, source);
        app.load("A");
    }

    @After
    public void close() throws Exception {
        if (app != null) {
            app.close();
        }
    }

    private static String notReinitialized(String fields) {
        return "Static initializer of class A changed, fields not reinitialized: [" + fields + "]. Restart is recommended.";
    }

    private static final String REST_CHANGED =
            "Static initializer of class A changed outside of the initializers of fields. Restart is recommended.";

    private void assertLog(String... expected) {
        assertEquals(Arrays.asList(expected), app.log());
    }

    @Test
    public void changedInitializerIsReported() throws Exception {
        start("class A { static final List<String> CODES = new ArrayList<>(Arrays.asList(\"A\", \"B\")); static Object o = \"x\" + CODES; }");
        app.hotswap("class A { static final List<String> CODES = new ArrayList<>(Arrays.asList(\"A\", \"B\", \"C\")); static Object o = \"x\" + CODES; }");
        assertEquals(Arrays.asList("A", "B"), app.get("A", "CODES"));
        assertLog(notReinitialized("CODES"));
    }

    @Test
    public void debuggerRedefinitionIsReported() throws Exception {
        start("class A { static List<String> l = Arrays.asList(\"A\"); }");
        app.debuggerHotswap("class A { static List<String> l = Arrays.asList(\"B\"); }");
        assertLog(notReinitialized("l"));
        app.debuggerHotswap("class A { static List<String> l = Arrays.asList(\"B\"); int i; }");
        assertLog();
        app.debuggerHotswap("class A { static List<String> l = Arrays.asList(\"C\"); int i; }");
        assertLog(notReinitialized("l"));
    }

    @Test
    public void unchangedInitializerIsNotReported() throws Exception {
        start("class A { static int i = Integer.parseInt(\"1\"); static List<String> l = Arrays.asList(\"A\"); int m() { return 1; } }");
        app.set("A", "i", 42);
        Object list = app.get("A", "l");
        // the constant pool differs
        app.hotswap("class A { int m() { System.gc(); return \"abc\".length() + 70000; } static int i = Integer.parseInt(\"1\"); static List<String> l = Arrays.asList(\"A\"); }");
        assertEquals(42, app.get("A", "i"));
        assertSame(list, app.get("A", "l"));
        assertLog();
    }

    @Test
    public void addedFieldIsInitialized() throws Exception {
        start("class A { static List<String> l = new ArrayList<>(Arrays.asList(\"A\")); }");
        app.set("A", "l", Arrays.asList("runtime"));
        app.hotswap("class A { static int added = Integer.parseInt(\"5\"); static List<String> l = new ArrayList<>(Arrays.asList(\"A\")); static final Map<String, String> MAP = new HashMap<>(); static { MAP.put(\"a\", \"b\"); } }");
        assertEquals(5, app.get("A", "added"));
        assertEquals(Collections.singletonMap("a", "b"), app.get("A", "MAP"));
        assertEquals(Arrays.asList("runtime"), app.get("A", "l"));
        assertLog();
    }

    /**
     * What the plugin does with side effects when a field is added.
     */
    @Test
    public void sideEffectRunsAgainWhenFieldIsAdded() throws Exception {
        start("class A { static final List<String> CODES = new ArrayList<>(); static { CODES.add(\"C\"); } }");
        app.hotswap("class A { static final List<String> CODES = new ArrayList<>(); static { CODES.add(\"C\"); } static int added = Integer.parseInt(\"5\"); }");
        assertEquals(5, app.get("A", "added"));
        assertEquals(Arrays.asList("C", "C"), app.get("A", "CODES"));
        assertLog();
    }

    @Test
    public void changedSideEffectIsReported() throws Exception {
        start("class A { static final List<String> CODES = new ArrayList<>(); static { CODES.add(\"C\"); System.setProperty(\"classinit\", \"1\"); } }");
        app.hotswap("class A { static final List<String> CODES = new ArrayList<>(); static { CODES.add(\"D\"); System.setProperty(\"classinit\", \"1\"); } }");
        assertEquals(Arrays.asList("C"), app.get("A", "CODES"));
        assertLog(notReinitialized("CODES"));
        app.hotswap("class A { static final List<String> CODES = new ArrayList<>(); static { CODES.add(\"D\"); System.setProperty(\"classinit\", \"2\"); } }");
        assertEquals("1", System.getProperty("classinit"));
        assertLog(REST_CHANGED);
    }

    @Test
    public void removedInitializerIsReported() throws Exception {
        start("class A { static int i = Integer.parseInt(\"1\"); static int j = Integer.parseInt(\"2\"); }");
        app.hotswap("class A { static int i; static int j = Integer.parseInt(\"2\"); }");
        assertEquals(1, app.get("A", "i"));
        assertLog(notReinitialized("i"));
        // no <clinit> left
        app.hotswap("class A { static int i; static int j; }");
        assertLog(notReinitialized("j"));
        app.hotswap("class A { static int i = Integer.parseInt(\"1\"); static int j; }");
        assertLog(notReinitialized("i"));
    }

    @Test
    public void removedFieldIsNotReported() throws Exception {
        start("class A { static int i = Integer.parseInt(\"1\"); static List<String> l = new ArrayList<>(); static { l.add(\"1\"); } }");
        app.hotswap("class A { static int i = Integer.parseInt(\"1\"); }");
        assertLog();
        app.hotswap("class A { }");
        assertLog();
    }

    @Test
    public void renumberedLambdaIsNotReported() throws Exception {
        start("class A { static Supplier<String> s = () -> \"1\" + A.class; static Function<String, String> f = x -> x + \"1\"; }");
        Object s = app.get("A", "s");
        app.hotswap("class A { static Supplier<String> first = () -> \"0\"; static { Runnable r = () -> first.get(); r.run(); }\n\n static Supplier<String> s = () -> \"1\" + A.class; static Function<String, String> f = x -> x + \"1\"; }");
        assertSame(s, app.get("A", "s"));
        assertNotNull(app.get("A", "first"));
        // the block with the lambda is not an initializer of the added field
        assertLog(REST_CHANGED);

        app.hotswap("class A { static Supplier<String> s = () -> \"1\" + A.class; static Supplier<String> first = () -> \"0\"; static { Runnable r = () -> first.get(); r.run(); } static Function<String, String> f = x -> x + \"1\"; }");
        assertLog();
    }

    @Test
    public void changedLambdaBodyIsReported() throws Exception {
        start("class A { static Supplier<Supplier<String>> s = () -> () -> \"1\"; static Runnable r = () -> { }; }");
        app.hotswap("class A { static Supplier<Supplier<String>> s = () -> () -> \"2\"; static Runnable r = () -> { }; }");
        assertLog(notReinitialized("s"));
    }

    @Test
    public void renumberedAnonymousClassIsNotReported() throws Exception {
        start("class A { static Object o = new Object() { public String toString() { return \"o\"; } }; }");
        app.hotswap("class A { static Runnable r = new Runnable() { public void run() { } }; static Object o = new Object() { public String toString() { return \"o\"; } }; }");
        assertLog();
    }

    @Test
    public void conditionalOperatorIsAnInitializer() throws Exception {
        start("class A { static String a = System.getProperty(\"none\") != null ? \"1\" : \"2\"; static int b = Integer.parseInt(\"1\"); void m() { assert b > 0; } }");
        app.hotswap("class A { static String a = System.getProperty(\"none\") != null ? \"1\" : \"3\"; static int b = Integer.parseInt(\"1\"); void m() { assert b > 0; } }");
        assertLog(notReinitialized("a"));
    }

    @Test
    public void controlFlowIsNotUnderstood() throws Exception {
        start("class A { static int a; static int b; static { for (int i = 0; i < 3; i++) a += i; try { b = Integer.parseInt(\"1\"); } catch (Exception e) { b = 2; } } }");
        app.hotswap("class A { static int a; static int b; static { for (int i = 0; i < 4; i++) a += i; try { b = Integer.parseInt(\"1\"); } catch (Exception e) { b = 2; } } }");
        assertLog(notReinitialized("a"));
        app.hotswap("class A { static int a; static int b; static { for (int i = 0; i < 4; i++) a += i; try { b = Integer.parseInt(\"1\"); } catch (Exception e) { b = 3; } } }");
        assertLog(notReinitialized("b"));
        assertEquals(3, app.get("A", "a"));
    }

    @Test
    public void twoChanges() throws Exception {
        start("class A { static List<String> l = Arrays.asList(\"1\"); static int i = Integer.parseInt(\"1\"); }");
        app.hotswap("class A { static List<String> l = Arrays.asList(\"2\"); static int i = Integer.parseInt(\"1\"); }");
        assertLog(notReinitialized("l"));
        app.hotswap("class A { static List<String> l = Arrays.asList(\"2\"); static int i = Integer.parseInt(\"2\"); }");
        assertLog(notReinitialized("i"));
        app.hotswap("class A { static List<String> l = Arrays.asList(\"1\"); static int i = Integer.parseInt(\"2\"); }");
        assertLog(notReinitialized("l"));
    }

    /**
     * The JVM passes the new bytecode to the transformer before it rejects it.
     */
    @Test
    public void rejectedRedefinition() throws Exception {
        start("class A { static List<String> l = Arrays.asList(\"1\"); }");
        rejected(false);
        assertLog();
        // the same as the rejected one
        app.hotswap("class A { static List<String> l = Arrays.asList(\"2\"); }");
        assertLog(notReinitialized("l"));
        rejected(true);
        assertLog();
        app.debuggerHotswap("class A { static List<String> l = Arrays.asList(\"2\"); int i; }");
        assertLog();
    }

    private void rejected(boolean debugger) throws Exception {
        // the superclass is final
        String source = "class A extends Base { static List<String> l = Arrays.asList(\"2\"); static Object added = \"1\" + l; } class Base { }";
        byte[] bytecode = withSuperclass(app.definitions(source).get(app.load("A")), "java.lang.String");
        ClassInitPlugin.reloadFlag = true;
        try {
            if (debugger) {
                PluginManager.getInstance().getInstrumentation().redefineClasses(
                        new ClassDefinition(app.load("A"), bytecode));
            } else {
                PluginManager.getInstance().hotswap(new HashMap<>(
                        Collections.<Class<?>, byte[]>singletonMap(app.load("A"), bytecode)));
            }
            fail("the redefinition should be rejected");
        } catch (IllegalStateException | UnsupportedOperationException | LinkageError | InternalError expected) {
            // expected
        }
        assertTrue(app.waitForReload());
        assertEquals(Arrays.asList("1"), app.get("A", "l"));
    }

    private static byte[] withSuperclass(byte[] bytecode, String superclass) throws Exception {
        ClassFile classFile = new ClassFile(new DataInputStream(new ByteArrayInputStream(bytecode)));
        classFile.setSuperclass(superclass);
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        classFile.write(new DataOutputStream(output));
        return output.toByteArray();
    }

    @Test
    public void reloadFlagIsResetWithoutStaticInitializer() throws Exception {
        start("class A { }");
        app.hotswap("class A { int i; }"); // waits for the flag
        assertLog();
    }

    @Test
    public void superclassAndSubclass() throws Exception {
        app = new App(null, "class A { static int i = Integer.parseInt(\"1\"); } class B extends A { static List<String> l = new ArrayList<>(); }");
        app.load("B");
        app.hotswap("class A { static int i = Integer.parseInt(\"2\"); int j; }");
        // B is redefined by the JVM as well and resets reloadFlag before the command of A runs
        final List<String> log = new ArrayList<>();
        WaitHelper.waitForCommand(new WaitHelper.Command() {
            @Override
            public boolean result() {
                return log.addAll(app.log());
            }
        });
        Thread.sleep(500);
        log.addAll(app.log());
        assertEquals(Arrays.asList(notReinitialized("i")), log);
    }

    // ---------------------------------------- enum ----------------------------------------

    @Test
    public void appendedEnumConstant() throws Exception {
        start("enum A { X(\"x\"), Y(\"y\"); static final Map<String, A> MAP = new HashMap<>(); static { for (A a : values()) MAP.put(a.v, a); } final String v; A(String v) { this.v = v; } }");
        Object x = app.get("A", "X");
        app.hotswap("enum A { X(\"x\"), Y(\"y\"), Z(\"z\"); static final Map<String, A> MAP = new HashMap<>(); static { for (A a : values()) MAP.put(a.v, a); } final String v; A(String v) { this.v = v; } }");
        assertSame(x, app.get("A", "X"));
        assertEquals("[X, Y, Z]", Arrays.toString((Object[]) app.call("A", "values")));
        assertEquals(3, ((Map<?, ?>) app.get("A", "MAP")).size());
        assertLog();
    }

    @Test
    public void removedEnumConstant() throws Exception {
        start("enum A { X, Y, Z }");
        Object x = app.get("A", "X");
        app.hotswap("enum A { X, Y }");
        assertSame(x, app.get("A", "X"));
        assertEquals("[X, Y]", Arrays.toString((Object[]) app.call("A", "values")));
        assertLog();
    }

    @Test
    public void reorderedEnumConstants() throws Exception {
        start("enum A { X, Y, Z }");
        Object x = app.get("A", "X");
        app.hotswap("enum A { Z, X, Y }");
        assertNotSame(x, app.get("A", "X"));
        assertEquals("[Z, X, Y]", Arrays.toString((Object[]) app.call("A", "values")));
        assertEquals(1, ((Enum<?>) app.get("A", "X")).ordinal());
        assertLog();
    }

    @Test
    public void changedEnumConstantIsReported() throws Exception {
        start("enum A { X(\"x\"), Y(\"y\"); final String v; A(String v) { this.v = v; } }");
        Object y = app.get("A", "Y");
        app.hotswap("enum A { X(\"x\"), Y(\"changed\"); final String v; A(String v) { this.v = v; } }");
        assertSame(y, app.get("A", "Y"));
        assertLog(notReinitialized("Y"));
    }

    // ---------------------------------------- JVM ----------------------------------------

    /**
     * A constant is not in the static initializer. The JVM copies the value of the field from the old class, while javac
     * copies the value to the code which uses it.
     */
    @Test
    public void constant() throws Exception {
        start("class A { static final int I = 1; static final String S = \"1\"; static Object[] get() { return new Object[] { I, S }; } }");
        app.hotswap("class A { static final int I = 2; static final String S = \"2\"; static Object[] get() { return new Object[] { I, S }; } }");
        assertEquals(1, app.get("A", "I"));
        assertEquals("1", app.get("A", "S"));
        assertEquals("[2, 2]", Arrays.toString((Object[]) app.call("A", "get")));
        assertLog();
        app.hotswap("class A { static final int I = 2; static final String S = \"2\"; static final int ADDED = 3; }");
        // the JVM initializes an added constant
        assertEquals(3, app.get("A", "ADDED"));
    }
}
