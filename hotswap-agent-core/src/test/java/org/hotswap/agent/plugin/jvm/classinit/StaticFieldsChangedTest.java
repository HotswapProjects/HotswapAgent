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
import static org.junit.Assert.assertNotSame;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.lang.instrument.ClassDefinition;
import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;

import org.hotswap.agent.command.Scheduler;
import org.hotswap.agent.command.impl.SchedulerImpl;
import org.hotswap.agent.config.PluginManager;
import org.hotswap.agent.javassist.bytecode.ClassFile;
import org.junit.After;
import org.junit.Test;

/**
 * classInit.staticFields=changed and all.
 */
public class StaticFieldsChangedTest {

    // counts calls of count(), in another class, so that it does not belong to the static initializer
    private static final String COUNTER =
            " class Counter { static List<String> calls = new ArrayList<>(); static synchronized <T> T count(String name, T value) { calls.add(name); return value; } }";

    private App app;

    private void start(String mode, String source) throws Exception {
        app = new App(mode, source, COUNTER);
        app.load("A");
        calls();
    }

    @After
    public void close() throws Exception {
        if (app != null) {
            app.close();
        }
    }

    private List<?> calls() throws Exception {
        Object calls = app.get("Counter", "calls");
        app.set("Counter", "calls", new ArrayList<>());
        return (List<?>) calls;
    }

    private void assertLog(String... expected) {
        List<String> lines = new ArrayList<>();
        for (String line : expected) {
            lines.add("Static initializer of class A " + line);
        }
        assertEquals(lines, app.log());
    }

    @Test
    public void changedInitializer() throws Exception {
        start("changed", "class A { static final List<String> CODES = new ArrayList<>(Arrays.asList(\"A\", \"B\")); static int i = Integer.parseInt(\"1\"); static List<String> l = Counter.count(\"l\", Arrays.asList(\"x\")); }");
        app.set("A", "i", 42);
        Object l = app.get("A", "l");
        app.hotswap("class A { static final List<String> CODES = new ArrayList<>(Arrays.asList(\"A\", \"B\", \"C\")); static int i = Integer.parseInt(\"1\"); static List<String> l = Counter.count(\"l\", Arrays.asList(\"x\")); }");
        assertEquals(Arrays.asList("A", "B", "C"), app.get("A", "CODES"));
        assertEquals(42, app.get("A", "i"));
        assertSame(l, app.get("A", "l"));
        assertEquals(Collections.emptyList(), calls());
        assertLog("changed, fields reinitialized: [CODES].");

        app.hotswap("class A { static final List<String> CODES = new ArrayList<>(Arrays.asList(\"A\", \"B\", \"C\")); static int i = Integer.parseInt(\"2\"); static List<String> l = Counter.count(\"l\", Arrays.asList(\"x\")); }");
        assertEquals(2, app.get("A", "i"));
        assertLog("changed, fields reinitialized: [i].");
    }

    @Test
    public void unchangedInitializer() throws Exception {
        start("changed", "class A { static final List<String> CODES = new ArrayList<>(); static int i = Counter.count(\"i\", 1); static { CODES.add(\"C\"); } }");
        app.set("A", "i", 42);
        app.hotswap("class A { static final List<String> CODES = new ArrayList<>(); static int i = Counter.count(\"i\", 1); static { CODES.add(\"C\"); } void m() { } }");
        assertEquals(42, app.get("A", "i"));
        assertEquals(Arrays.asList("C"), app.get("A", "CODES"));
        assertEquals(Collections.emptyList(), calls());
        assertLog();
    }

    @Test
    public void debuggerRedefinition() throws Exception {
        start("changed", "class A { static List<String> l = Arrays.asList(\"1\"); }");
        app.debuggerHotswap("class A { static List<String> l = Arrays.asList(\"2\"); }");
        assertEquals(Arrays.asList("2"), app.get("A", "l"));
        app.debuggerHotswap("class A { static List<String> l = Arrays.asList(\"3\"); }");
        assertEquals(Arrays.asList("3"), app.get("A", "l"));
    }

    @Test
    public void addedField() throws Exception {
        start("changed", "class A { static List<String> codes = new ArrayList<>(); static int i = Counter.count(\"i\", 1); static { codes.add(\"C\"); } }");
        app.hotswap("class A { static List<String> codes = new ArrayList<>(); static int i = Counter.count(\"i\", 1); static { codes.add(\"C\"); }"
                + " static Object added = Counter.count(\"added\", \"5\"); static final Map<String, String> MAP = new HashMap<>(); static { MAP.put(\"a\", \"b\"); }"
                + " static final List<String> LOCAL; static { List<String> l = new ArrayList<>(); l.add(\"x\"); LOCAL = l; } }");
        assertEquals("5", app.get("A", "added"));
        assertEquals(Collections.singletonMap("a", "b"), app.get("A", "MAP"));
        assertEquals(Arrays.asList("x"), app.get("A", "LOCAL"));
        // not done again
        assertEquals(Arrays.asList("C"), app.get("A", "codes"));
        assertEquals(Arrays.asList("added"), calls());
        assertLog();
    }

    @Test
    public void addedAndChangedField() throws Exception {
        start("changed", "class A { static int i = Counter.count(\"i\", 1); static int j = Counter.count(\"j\", 1); }");
        app.hotswap("class A { static int added = Counter.count(\"added\", 3); static int i = Counter.count(\"i\", 1); static int j = Counter.count(\"j\", 2 + added); }");
        assertEquals(5, app.get("A", "j"));
        assertEquals(Arrays.asList("added", "j"), calls());
        assertLog("changed, fields reinitialized: [j].");
    }

    @Test
    public void changedSideEffect() throws Exception {
        start("changed", "class A { static List<String> codes = new ArrayList<>(); static int i = Counter.count(\"i\", 1); static { codes.add(\"C\"); } }");
        app.hotswap("class A { static List<String> codes = new ArrayList<>(); static int i = Counter.count(\"i\", 2); static { codes.add(\"D\"); } }");
        assertEquals(Arrays.asList("C"), app.get("A", "codes"));
        assertEquals(1, app.get("A", "i"));
        assertEquals(Collections.emptyList(), calls());
        assertLog("changed, fields not reinitialized: [codes, i].");
    }

    /**
     * Initialized alone it would lose what the block added.
     */
    @Test
    public void changedFieldModifiedByBlock() throws Exception {
        start("changed", "class A { static List<String> codes = new ArrayList<>(Arrays.asList(\"A\")); static List<String> other = Arrays.asList(\"A\"); static { codes.add(\"C\"); } }");
        app.hotswap("class A { static List<String> codes = new ArrayList<>(Arrays.asList(\"B\")); static List<String> other = Arrays.asList(\"B\"); static { codes.add(\"C\"); } }");
        assertEquals(Arrays.asList("A", "C"), app.get("A", "codes"));
        assertEquals(Arrays.asList("B"), app.get("A", "other"));
        assertLog("changed, fields reinitialized: [other], fields not reinitialized: [codes].");
    }

    @Test
    public void removedInitializer() throws Exception {
        start("changed", "class A { static int i = Counter.count(\"i\", 1); static int j = Counter.count(\"j\", 1); }");
        app.hotswap("class A { static int i; static int j = Counter.count(\"j\", 1); }");
        assertEquals(1, app.get("A", "i"));
        assertLog("changed, fields not reinitialized: [i].");
    }

    @Test
    public void controlFlow() throws Exception {
        start("changed", "class A { static String a = System.getProperty(\"none\") != null ? \"1\" : \"2\"; static int b = Counter.count(\"b\", 1); static int c; static int d = Counter.count(\"d\", 1);"
                + " static { for (int i = 0; i < 3; i++) c += i; try { d = Integer.parseInt(\"1\"); } catch (Exception e) { d = 2; } } void m() { assert b > 0; } }");
        app.hotswap("class A { static String a = System.getProperty(\"none\") != null ? \"1\" : \"3\"; static int b = Counter.count(\"b\", 1); static int c; static int d = Counter.count(\"d\", 1);"
                + " static { for (int i = 0; i < 3; i++) c += i; try { d = Integer.parseInt(\"1\"); } catch (Exception e) { d = 2; } } void m() { assert b > 0; } }");
        assertEquals("3", app.get("A", "a"));
        assertEquals(3, app.get("A", "c"));
        assertEquals(Collections.emptyList(), calls());
        assertLog("changed, fields reinitialized: [a].");
        app.hotswap("class A { static String a = System.getProperty(\"none\") != null ? \"1\" : \"3\"; static int b = Counter.count(\"b\", 1); static int c; static int d = Counter.count(\"d\", 2);"
                + " static { for (int i = 0; i < 3; i++) c += i; try { d = Integer.parseInt(\"1\"); } catch (Exception e) { d = 2; } } void m() { assert b > 0; } }");
        assertEquals(1, app.get("A", "d"));
        assertLog("changed, fields not reinitialized: [d].");
    }

    /**
     * The block reads the field.
     */
    @Test
    public void loopInBlock() throws Exception {
        String source = "class A { static int a = Counter.count(\"a\", %d); static int b; static { for (;;) { Counter.count(\"block\", 1); if (a >= 1) break; } b = 1; } %s }";
        start("changed", String.format(source, 1, ""));
        app.hotswap(String.format(source, 2, ""));
        assertEquals(1, app.get("A", "a"));
        assertLog("changed, fields not reinitialized: [a].");
        // the block does not run when a field is added
        app.hotswap(String.format(source, 2, "static int c = Counter.count(\"c\", 3);"));
        assertEquals(3, app.get("A", "c"));
        assertEquals(Arrays.asList("c"), calls());
        assertLog();
    }

    @Test
    public void lambdas() throws Exception {
        start("changed", "class A { static Supplier<String> s = () -> \"1\"; static Supplier<String> t = () -> \"t\"; }");
        Object s = app.get("A", "s");
        Object t = app.get("A", "t");
        app.hotswap("class A { static Supplier<String> added = () -> \"0\"; static Supplier<String> s = () -> \"1\"; static Supplier<String> t = () -> \"t\"; }");
        assertSame(s, app.get("A", "s"));
        assertSame(t, app.get("A", "t"));
        assertLog();
        app.hotswap("class A { static Supplier<String> added = () -> \"0\"; static Supplier<String> s = () -> \"2\"; static Supplier<String> t = () -> \"t\"; }");
        assertNotSame(s, app.get("A", "s"));
        assertSame(t, app.get("A", "t"));
        assertEquals("2", ((Supplier<?>) app.get("A", "s")).get());
        assertLog("changed, fields reinitialized: [s].");
    }

    @Test
    public void singletonKeepsIdentity() throws Exception {
        start("changed", "class A { static int limit = Integer.parseInt(\"1\"); static final A INSTANCE = new A(); A() { Counter.count(\"new\", 1); } }");
        Object instance = app.get("A", "INSTANCE");
        app.hotswap("class A { static int limit = Integer.parseInt(\"2\"); static final A INSTANCE = new A(); A() { Counter.count(\"new\", 1); } }");
        assertEquals(2, app.get("A", "limit"));
        assertSame(instance, app.get("A", "INSTANCE"));
        assertEquals(Collections.emptyList(), calls());
        assertLog("changed, fields reinitialized: [limit].");
    }

    @Test
    public void fieldInitializedFromChangedOne() throws Exception {
        start("changed", "class A { static int a = Integer.parseInt(\"1\"); static Integer b = a + 1; }");
        app.hotswap("class A { static int a = Integer.parseInt(\"2\"); static Integer b = a + 1; }");
        assertEquals(2, app.get("A", "a"));
        assertEquals(2, app.get("A", "b"));
        assertLog("changed, fields reinitialized: [a], fields initialized from the previous values: [b].");
    }

    @Test
    public void fieldAddedWithChangedOne() throws Exception {
        start("changed", "class A { static int i = Integer.parseInt(\"1\"); }");
        app.hotswap("class A { static int i = Integer.parseInt(\"2\"); static int j = i; }");
        assertEquals(2, app.get("A", "j"));
        assertLog("changed, fields reinitialized: [i].");
    }

    @Test
    public void constantChangedToExpression() throws Exception {
        start("changed", "class A { static final int I = 1; }");
        app.hotswap("class A { static final int I = Integer.parseInt(\"2\"); }");
        assertEquals(2, app.get("A", "I"));
        assertLog("changed, fields reinitialized: [I].");
    }

    @Test
    public void changedType() throws Exception {
        start("changed", "class A { static int i = Integer.parseInt(\"1\"); }");
        app.hotswap("class A { static Object i = Integer.valueOf(\"1\"); }");
        assertEquals(1, app.get("A", "i"));
        assertLog("changed, fields reinitialized: [i].");
    }

    /**
     * The initializer of the previous version, which is still in the class, must not run.
     */
    @Test
    public void rejectedRedefinition() throws Exception {
        start("changed", "class A { static int i = Counter.count(\"i\", 1); }");
        app.hotswap("class A { static int i = Counter.count(\"i\", 2); }");
        assertEquals(Arrays.asList("i"), calls());
        app.set("A", "i", 42);
        assertLog("changed, fields reinitialized: [i].");

        byte[] bytecode = app.definitions("class A { static int i = Counter.count(\"i\", 3); static Object added = \"1\" + i; }").get(app.load("A"));
        ClassFile classFile = new ClassFile(new DataInputStream(new ByteArrayInputStream(bytecode)));
        classFile.setSuperclass("java.lang.String"); // final
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        classFile.write(new DataOutputStream(output));
        app.rejected("A", () -> PluginManager.getInstance().hotswap(new HashMap<>(
                Collections.<Class<?>, byte[]>singletonMap(app.load("A"), output.toByteArray()))));
        assertEquals(42, app.get("A", "i"));
        assertEquals(Collections.emptyList(), calls());
        assertLog();

        // the same initializer as the last successful version
        app.hotswap("class A { static int i = Counter.count(\"i\", 2); int j; }");
        assertEquals(42, app.get("A", "i"));
        assertLog();
        // the same as the rejected one
        app.hotswap("class A { static int i = Counter.count(\"i\", 3); int j; }");
        assertEquals(3, app.get("A", "i"));
        assertLog("changed, fields reinitialized: [i].");
    }

    /**
     * v1 -> v2 adds a field, v2 -> v3 is rejected by the JVM after the transformers ran, before the command of v2 runs.
     */
    @Test
    public void addedFieldAfterRejectedRedefinition() throws Exception {
        start("changed", "class A { static int i = Integer.parseInt(\"1\"); }");
        redefineAndReject("class A { static int i = Integer.parseInt(\"1\"); static Map<String, String> CACHE = new HashMap<>(); }");
        assertEquals(new HashMap<>(), app.get("A", "CACHE"));
    }

    /**
     * v1 -> v2 changes an initializer, v2 -> v3 is rejected before the command of v2 runs.
     */
    @Test
    public void changedInitializerAfterRejectedRedefinition() throws Exception {
        start("changed", "class A { static int i = Counter.count(\"i\", 1); }");
        redefineAndReject("class A { static int i = Counter.count(\"i\", 2); }");
        assertEquals(2, app.get("A", "i"));
        assertEquals(Arrays.asList("i"), calls());
        assertLog("changed, fields reinitialized: [i].");

        // compared with v2
        app.hotswap("class A { static int i = Counter.count(\"i\", 2); int j; }");
        assertEquals(Collections.emptyList(), calls());
        assertLog();
    }

    /**
     * Redefine A by HotswapAgent with the source, then with the same bytecode and a final superclass, which the JVM
     * rejects after the transformers ran. The command of the first redefinition waits for its timeout, as on DCEVM.
     */
    private void redefineAndReject(String source) throws Exception {
        Map<Class<?>, byte[]> second = app.definitions(source);
        ClassFile classFile = new ClassFile(new DataInputStream(new ByteArrayInputStream(second.get(app.load("A")))));
        classFile.setSuperclass("java.lang.String"); // final
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        classFile.write(new DataOutputStream(output));
        final Map<Class<?>, byte[]> third = new HashMap<>(Collections.<Class<?>, byte[]>singletonMap(app.load("A"), output.toByteArray()));

        SchedulerImpl scheduler = new SchedulerImpl(false);
        scheduler.run();
        Scheduler previous = setScheduler(scheduler);
        try {
            PluginManager.getInstance().hotswap(second);
            app.rejected("A", () -> PluginManager.getInstance().hotswap(third));
            // the command of the first redefinition may still wait for its timeout: it must run on this scheduler
            assertTrue("reloadFlag is not reset", app.waitForReload());
        } finally {
            setScheduler(previous);
            scheduler.stop();
        }
    }

    private static Scheduler setScheduler(Scheduler scheduler) throws Exception {
        Field field = PluginManager.class.getDeclaredField("scheduler");
        field.setAccessible(true);
        Scheduler previous = (Scheduler) field.get(PluginManager.getInstance());
        field.set(PluginManager.getInstance(), scheduler);
        return previous;
    }

    @Test
    public void pendingChangedSurvivesClear() throws Exception {
        pendingPolicy("changed", null);
    }

    @Test
    public void pendingAllSurvivesClear() throws Exception {
        pendingPolicy("all", null);
    }

    @Test
    public void pendingAllSurvivesChanged() throws Exception {
        pendingPolicy("all", "changed");
    }

    private void pendingPolicy(String firstMode, String secondMode) throws Exception {
        String source = "class A { static int i = Counter.count(\"i\", %d); static int j = Counter.count(\"j\", 1); %s }";
        start("new", String.format(source, 1, ""));
        app.set("A", "j", 42);
        Map<Class<?>, byte[]> first = app.definitions(String.format(source, 2, ""));
        Map<Class<?>, byte[]> second = app.definitions(String.format(source, 2, "void added() {}"));
        PluginManager manager = PluginManager.getInstance();
        // Keep both commands queued even on JBR, independently of compilation time.
        SchedulerImpl scheduler = new SchedulerImpl(false);
        Scheduler previous = setScheduler(scheduler);
        try {
            manager.setStaticFieldPolicy("A", firstMode);
            manager.hotswap(first);
            if (secondMode == null) {
                manager.clearStaticFieldPolicy("A");
            } else {
                manager.setStaticFieldPolicy("A", secondMode);
            }
            manager.hotswap(second);
            scheduler.run();
            assertTrue("reloadFlag is not reset", app.waitForReload());
        } finally {
            manager.clearStaticFieldPolicy("A");
            setScheduler(previous);
            scheduler.stop();
        }
        assertEquals(2, app.get("A", "i"));
        boolean all = firstMode.equals("all");
        assertEquals(all ? 1 : 42, app.get("A", "j"));
        assertEquals(all ? Arrays.asList("i", "j") : Arrays.asList("i"), calls());

        app.hotswap(String.format(source, 3, ""));
        assertEquals(2, app.get("A", "i"));
        assertEquals(Collections.emptyList(), calls());
    }

    /**
     * The initializer of the second redefinition initializes also the field added by the first one.
     */
    @Test
    public void pendingNewThenAllRunsInitializerOnce() throws Exception {
        pendingNew("all", false);
        assertEquals(1, app.get("A", "i"));
        assertEquals(Arrays.asList("i", "added", "block"), calls());
    }

    @Test
    public void pendingNewThenChangedRunsInitializerOnce() throws Exception {
        pendingNew("changed", false);
        assertEquals(42, app.get("A", "i"));
        assertEquals(Arrays.asList("added"), calls());
    }

    /**
     * The command of the rejected redefinition does nothing, the first one must initialize the added field.
     */
    @Test
    public void pendingNewRunsWhenAllIsRejected() throws Exception {
        pendingNew("all", true);
        assertEquals(42, app.get("A", "i"));
        assertEquals(1, Collections.frequency(calls(), "added"));
    }

    private void pendingNew(String secondMode, boolean reject) throws Exception {
        String source = "class A { static int i = Counter.count(\"i\", 1); %s static { Counter.count(\"block\", 0); } %s }";
        String added = "static String added = Counter.count(\"added\", \"5\");";
        start("new", String.format(source, "", ""));
        app.set("A", "i", 42);
        Map<Class<?>, byte[]> first = app.definitions(String.format(source, added, ""));
        Map<Class<?>, byte[]> second = app.definitions(String.format(source, added, "void added() {}"));
        PluginManager manager = PluginManager.getInstance();
        queued(() -> {
            manager.hotswap(first);
            manager.setStaticFieldPolicy("A", secondMode);
            if (reject) {
                rejectByJvm(second, false);
            } else {
                manager.hotswap(second);
            }
        });
        assertEquals("5", app.get("A", "added"));
    }

    /**
     * all -> rejected -> new, before any command runs.
     */
    @Test
    public void pendingAllSurvivesRejectedRedefinition() throws Exception {
        pendingAllThenRejected(false);
    }

    @Test
    public void pendingAllSurvivesRejectedDebuggerRedefinition() throws Exception {
        pendingAllThenRejected(true);
    }

    private void pendingAllThenRejected(boolean debugger) throws Exception {
        String source = "class A { static int i = Counter.count(\"i\", 1); %s }";
        start("new", String.format(source, ""));
        app.set("A", "i", 42);
        Map<Class<?>, byte[]> first = app.definitions(String.format(source, "void first() {}"));
        Map<Class<?>, byte[]> rejected = app.definitions(String.format(source, "void rejected() {}"));
        Map<Class<?>, byte[]> last = app.definitions(String.format(source, "void last() {}"));
        PluginManager manager = PluginManager.getInstance();
        queued(() -> {
            manager.setStaticFieldPolicy("A", "all");
            redefine(first, debugger);
            rejectByJvm(rejected, debugger);
            manager.clearStaticFieldPolicy("A");
            redefine(last, debugger);
        });
        assertEquals(1, app.get("A", "i"));
        assertEquals(Arrays.asList("i"), calls());
    }

    /**
     * all is rejected -> changed -> new. The later redefinitions move the counter of the class, all must not be taken
     * for accepted.
     */
    @Test
    public void rejectedAllIsNotCarried() throws Exception {
        rejectedAllThenChanged(false, false);
    }

    @Test
    public void rejectedDebuggerAllIsNotCarried() throws Exception {
        rejectedAllThenChanged(true, true);
    }

    @Test
    public void rejectedDebuggerAllIsNotCarriedByAgent() throws Exception {
        rejectedAllThenChanged(true, false);
    }

    private void rejectedAllThenChanged(boolean debuggerRejected, boolean debugger) throws Exception {
        String source = "class A { static int i = Counter.count(\"i\", %d); static int keep = Counter.count(\"keep\", 7); %s }";
        start("new", String.format(source, 1, ""));
        app.set("A", "keep", 42);
        Map<Class<?>, byte[]> rejected = app.definitions(String.format(source, 1, "void rejected() {}"));
        Map<Class<?>, byte[]> changed = app.definitions(String.format(source, 2, "void changed() {}"));
        Map<Class<?>, byte[]> last = app.definitions(String.format(source, 2, "void last() {}"));
        PluginManager manager = PluginManager.getInstance();
        queued(() -> {
            manager.setStaticFieldPolicy("A", "all");
            rejectByJvm(rejected, debuggerRejected);
            manager.setStaticFieldPolicy("A", "changed");
            redefine(changed, debugger);
            manager.clearStaticFieldPolicy("A");
            redefine(last, debugger);
        });
        assertEquals(2, app.get("A", "i"));
        assertEquals(42, app.get("A", "keep"));
        assertEquals(Arrays.asList("i"), calls());
    }

    /**
     * Run the redefinitions of A before any of their commands.
     */
    private void queued(App.Redefinition redefinitions) throws Exception {
        SchedulerImpl scheduler = new SchedulerImpl(false);
        Scheduler previous = setScheduler(scheduler);
        try {
            redefinitions.run();
            scheduler.run();
            assertTrue("reloadFlag is not reset", app.waitForReload());
        } finally {
            PluginManager.getInstance().clearStaticFieldPolicy("A");
            setScheduler(previous);
            scheduler.stop();
        }
    }

    /**
     * @param debugger HotswapAgent is not told whether it succeeded
     */
    private static void redefine(Map<Class<?>, byte[]> definitions, boolean debugger) throws Exception {
        if (!debugger) {
            PluginManager.getInstance().hotswap(definitions);
            return;
        }
        for (Map.Entry<Class<?>, byte[]> definition : definitions.entrySet()) {
            PluginManager.getInstance().getInstrumentation().redefineClasses(
                    new ClassDefinition(definition.getKey(), definition.getValue()));
        }
    }

    /**
     * Redefine A with a final superclass, which the JVM rejects after the transformers ran.
     */
    private static void rejectByJvm(Map<Class<?>, byte[]> definitions, boolean debugger) throws Exception {
        Map<Class<?>, byte[]> invalid = new HashMap<>();
        for (Map.Entry<Class<?>, byte[]> definition : definitions.entrySet()) {
            ClassFile classFile = new ClassFile(new DataInputStream(new ByteArrayInputStream(definition.getValue())));
            classFile.setSuperclass("java.lang.String");
            ByteArrayOutputStream output = new ByteArrayOutputStream();
            classFile.write(new DataOutputStream(output));
            invalid.put(definition.getKey(), output.toByteArray());
        }
        try {
            redefine(invalid, debugger);
        } catch (IllegalStateException | UnsupportedOperationException | LinkageError | InternalError expected) {
            return;
        }
        throw new AssertionError("the redefinition should be rejected");
    }

    /**
     * The second change comes before the first one is done.
     */
    @Test
    public void twoChangesAtOnce() throws Exception {
        start("changed", "class A { static int i = Integer.parseInt(\"1\"); static int j = Integer.parseInt(\"1\"); }");
        Map<Class<?>, byte[]> first = app.definitions("class A { static int i = Integer.parseInt(\"2\"); static int j = Integer.parseInt(\"1\"); }");
        PluginManager.getInstance().hotswap(first);
        app.hotswap("class A { static int i = Integer.parseInt(\"2\"); static int j = Integer.parseInt(\"2\"); }");
        assertEquals(2, app.get("A", "i"));
        assertEquals(2, app.get("A", "j"));
    }

    @Test
    public void interfaceField() throws Exception {
        start("changed", "interface A { List<String> L = Arrays.asList(\"1\"); Object O = Counter.count(\"o\", \"o\"); }");
        app.get("A", "L");
        calls();
        app.hotswap("interface A { List<String> L = Arrays.asList(\"2\"); Object O = Counter.count(\"o\", \"o\"); }");
        assertEquals(Arrays.asList("2"), app.get("A", "L"));
        assertEquals(Collections.emptyList(), calls());
        assertLog("changed, fields reinitialized: [L].");
    }

    // ---------------------------------------- enum ----------------------------------------

    private static final String ENUM_BODY = " static final Map<String, A> MAP = new HashMap<>(); static int i = Counter.count(\"i\", %d); static { for (A a : values()) MAP.put(a.v, a); } final String v; A(String v) { this.v = v; Counter.count(\"new\", v); } }";

    private static String enumSource(String constants, int i) {
        return "enum A { " + constants + ";" + String.format(ENUM_BODY, i);
    }

    @Test
    public void enumField() throws Exception {
        start("changed", enumSource("X(\"x\"), Y(\"y\")", 1));
        Object x = app.get("A", "X");
        app.hotswap(enumSource("X(\"x\"), Y(\"y\")", 2));
        assertSame(x, app.get("A", "X"));
        // the block calls values()
        assertEquals(1, app.get("A", "i"));
        assertEquals(Collections.emptyList(), calls());
        assertLog("changed, fields not reinitialized: [i].");
    }

    @Test
    public void enumFieldWithoutBlock() throws Exception {
        start("changed", "enum A { X, Y; static int i = Counter.count(\"i\", 1); A() { Counter.count(\"new\", 1); } }");
        Object x = app.get("A", "X");
        app.hotswap("enum A { X, Y; static int i = Counter.count(\"i\", 2); A() { Counter.count(\"new\", 1); } }");
        assertSame(x, app.get("A", "X"));
        assertEquals(2, app.get("A", "i"));
        assertEquals(Arrays.asList("i"), calls());
        assertLog("changed, fields reinitialized: [i].");
    }

    @Test
    public void appendedEnumConstant() throws Exception {
        for (String mode : new String[]{"new", "changed", "all"}) {
            start(mode, enumSource("X(\"x\"), Y(\"y\")", 1));
            Object x = app.get("A", "X");
            app.hotswap(enumSource("X(\"x\"), Y(\"y\"), Z(\"z\")", 1));
            assertSame(x, app.get("A", "X"));
            assertEquals("[X, Y, Z]", Arrays.toString((Object[]) app.call("A", "values")));
            assertEquals(3, ((Map<?, ?>) app.get("A", "MAP")).size());
            app.close();
        }
        app = null;
    }

    @Test
    public void removedEnumConstant() throws Exception {
        for (String mode : new String[]{"new", "changed", "all"}) {
            start(mode, enumSource("X(\"x\"), Y(\"y\")", 1));
            Object x = app.get("A", "X");
            app.hotswap(enumSource("X(\"x\")", 1));
            assertSame(x, app.get("A", "X"));
            assertEquals("[X]", Arrays.toString((Object[]) app.call("A", "values")));
            app.close();
        }
        app = null;
    }

    @Test
    public void reorderedEnumConstants() throws Exception {
        for (String mode : new String[]{"new", "changed", "all"}) {
            start(mode, enumSource("X(\"x\"), Y(\"y\")", 1));
            Object x = app.get("A", "X");
            app.hotswap(enumSource("Y(\"y\"), X(\"x\")", 1));
            assertNotSame(x, app.get("A", "X"));
            assertEquals("[Y, X]", Arrays.toString((Object[]) app.call("A", "values")));
            assertEquals(1, ((Enum<?>) app.get("A", "X")).ordinal());
            app.close();
        }
        app = null;
    }

    /**
     * Neither the constructors of kept constants nor unrelated blocks run again.
     */
    @Test
    public void fieldAddedToEnum() throws Exception {
        String source = "enum A { X, Y; A() { Counter.count(\"new\", 1); } static { Counter.count(\"block\", 1); } %s public String toString() { return \"t\"; } }";
        start("changed", String.format(source, ""));
        Object x = app.get("A", "X");
        app.hotswap(String.format(source, "static int i = Counter.count(\"i\", 1);"));
        assertEquals(1, app.get("A", "i"));
        assertSame(x, app.get("A", "X"));
        assertEquals(Arrays.asList("i"), calls());
        assertLog();
    }

    @Test
    public void constructorsOfKeptConstantsDoNotRun() throws Exception {
        for (String mode : new String[]{"changed", "all"}) {
            String source = "enum A { X(\"x\"), Y(\"y\")%s; static int i = Integer.parseInt(\"1\"); A(String v) { Counter.count(v, this); } }";
            start(mode, String.format(source, ""));
            Object x = app.get("A", "X");
            app.hotswap(String.format(source, ", Z(\"z\")"));
            assertSame(x, app.get("A", "X"));
            assertEquals("[X, Y, Z]", Arrays.toString((Object[]) app.call("A", "values")));
            assertEquals(Arrays.asList("z"), calls());
            app.close();
        }
        app = null;
    }

    @Test
    public void allDoesNotCreateEnumConstants() throws Exception {
        String source = "enum A { X, Y; static int i = Counter.count(\"i\", %d); A() { Counter.count(\"new\", this); } }";
        start("all", String.format(source, 1));
        Object x = app.get("A", "X");
        app.hotswap(String.format(source, 2));
        assertSame(x, app.get("A", "X"));
        assertEquals(2, app.get("A", "i"));
        assertEquals("[X, Y]", Arrays.toString((Object[]) app.call("A", "values")));
        assertEquals(Arrays.asList("i"), calls());
        assertLog("changed, fields reinitialized: [i].");
    }

    @Test
    public void changedEnumConstantKeepsIdentity() throws Exception {
        for (String mode : new String[]{"changed", "all"}) {
            start(mode, "enum A { X(\"x\"); final String v; A(String v) { this.v = v; } }");
            Object x = app.get("A", "X");
            app.hotswap("enum A { X(\"y\"); final String v; A(String v) { this.v = v; } }");
            assertSame(x, app.get("A", "X"));
            assertLog("changed, fields not reinitialized: [X].");
            app.close();
        }
        app = null;
    }

    // ---------------------------------------- all ----------------------------------------

    @Test
    public void allFields() throws Exception {
        start("all", "class A { static List<String> codes = new ArrayList<>(); static int i = Counter.count(\"i\", 1); static { codes.add(\"C\"); } }");
        app.set("A", "i", 42);
        app.hotswap("class A { static List<String> codes = new ArrayList<>(); static int i = Counter.count(\"i\", 1); static { codes.add(\"C\"); } void m() { } }");
        assertEquals(1, app.get("A", "i"));
        assertEquals(Arrays.asList("C"), app.get("A", "codes"));
        assertEquals(Arrays.asList("i"), calls());
        assertLog();
        app.hotswap("class A { static List<String> codes = new ArrayList<>(); static int i = Counter.count(\"i\", 1); static { codes.add(\"D\"); } void m() { } }");
        assertEquals(Arrays.asList("D"), app.get("A", "codes"));
        assertLog("changed, fields reinitialized: [codes, i].");
    }

    @Test
    public void allRunsBlockWithoutField() throws Exception {
        start("all", "class A { static { Counter.count(\"block\", 1); } }");
        app.hotswap("class A { static { Counter.count(\"block\", 1); } void m() { } }");
        assertEquals(Arrays.asList("block"), calls());
        assertLog();
    }

    /**
     * The command of the first redefinition must not run the code of the second one, or it runs twice.
     */
    @Test
    public void twoRedefinitionsAtOnce() throws Exception {
        for (String mode : new String[]{"changed", "all"}) {
            String source = "class A { static Object o = Counter.count(\"%s\", \"o\"); }";
            start(mode, String.format(source, "v1"));
            PluginManager.getInstance().hotswap(app.definitions(String.format(source, "v2")));
            app.hotswap(String.format(source, "v3"));
            // JBR runs the command of the first one immediately
            List<?> calls = calls();
            assertEquals(calls.toString(), Collections.singletonList("v3"), calls.subList(calls.size() - 1, calls.size()));
            assertEquals(calls.toString(), 1, Collections.frequency(calls, "v3"));
            app.close();
        }
        app = null;
    }

    @Test
    public void unknownModeIsNew() throws Exception {
        start("typo", "class A { static List<String> l = Arrays.asList(\"1\"); }");
        app.hotswap("class A { static List<String> l = Arrays.asList(\"2\"); }");
        assertEquals(Arrays.asList("1"), app.get("A", "l"));
    }

    // ---------------------------------------- JIT ----------------------------------------

    /**
     * The value of a static final field is compiled into the method.
     */
    @Test
    public void compiledMethod() throws Exception {
        for (String version : new String[]{"2", "3", "4"}) {
            String old = String.valueOf(Integer.parseInt(version) - 1);
            String source = "class A { static final int I = Integer.parseInt(\"%s\"); static final int[] ARRAY = { %s }; static final List<String> L = new ArrayList<>(Arrays.asList(\"%s\"));"
                    + " static int hot() { return I * 10000 + ARRAY[0] * 100 + L.get(0).charAt(0) - '0'; }"
                    + " static Object warm() { long sum = 0; for (int i = 0; i < 2000000; i++) sum += hot(); return sum / 2000000; } }";
            if (app == null) {
                start("changed", String.format(source, old, old, old));
            }
            assertEquals(10101L * Integer.parseInt(old), app.call("A", "warm"));
            app.call("A", "warm");
            app.hotswap(String.format(source, version, version, version));
            for (int i = 0; i < 5; i++) {
                assertEquals(10101L * Integer.parseInt(version), app.call("A", "warm"));
            }
            assertLog("changed, fields reinitialized: [ARRAY, I, L].");
        }
    }

    /**
     * The method runs all the time, so it may be compiled between the redefinition and the initialization.
     */
    @Test
    public void methodCompiledDuringRedefinition() throws Exception {
        String source = "class A { static final int I = Integer.parseInt(\"%d\"); static int hot() { return I; } }";
        String loop = " class B { static volatile boolean stop; static volatile int seen;"
                + " static void loop() { while (!stop) { int max = 0; for (int i = 0; i < 100000; i++) max = Math.max(max, A.hot()); seen = max; } } }";
        start("changed", String.format(source, 0) + loop);
        app.load("B");
        Thread thread = new Thread(() -> {
            try {
                app.call("B", "loop");
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        });
        thread.start();
        try {
            for (int version = 1; version <= 10; version++) {
                Thread.sleep(100);
                app.hotswap(String.format(source, version));
                for (int i = 0; i < 10; i++) {
                    Thread.sleep(i == 0 ? 100 : 5);
                    assertEquals(version, app.get("B", "seen"));
                }
            }
        } finally {
            app.set("B", "stop", true);
            thread.join();
        }
    }
}
