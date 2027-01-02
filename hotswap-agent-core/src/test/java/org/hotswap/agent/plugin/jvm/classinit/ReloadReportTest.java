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
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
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

import org.hotswap.agent.config.PluginManager;
import org.hotswap.agent.javassist.bytecode.ClassFile;
import org.hotswap.agent.plugin.jvm.ClassInitPlugin;
import org.hotswap.agent.reload.ReloadReport;
import org.hotswap.agent.reload.ReloadReport.ClassReport;
import org.hotswap.agent.reload.ReloadReport.ClassReport.Source;
import org.hotswap.agent.reload.ReloadReport.ClassReport.Status;
import org.hotswap.agent.reload.ReloadReport.Message;
import org.hotswap.agent.reload.ReloadReport.State;
import org.hotswap.agent.reload.ReloadTracker;
import org.hotswap.agent.util.test.WaitHelper;
import org.junit.After;
import org.junit.Test;

/**
 * The report of a reload by HotswapAgent and by a debugger.
 */
public class ReloadReportTest {

    private App app;

    // the last reload before the test
    private long since;

    private void start(String mode, String source) throws Exception {
        app = new App(mode, source);
        app.load("A");
        assertTrue("Reload in progress", WaitHelper.waitForCommand(new WaitHelper.Command() {
            @Override
            public boolean result() {
                return !tracker().isReloading();
            }
        }, 15000));
        ReloadReport last = tracker().getLast();
        since = last != null ? last.getId() : 0;
    }

    @After
    public void close() throws Exception {
        if (app != null) {
            app.close();
        }
    }

    private static ReloadTracker tracker() {
        return PluginManager.getInstance().getReloadTracker();
    }

    private ReloadReport report() throws Exception {
        ReloadReport report = tracker().waitForReload(since, 15000);
        assertNotNull("No report", report);
        return report;
    }

    private static ClassReport classA(ReloadReport report) {
        assertEquals(report.toString(), 1, report.getClasses().size());
        ClassReport classA = report.getClasses().get(0);
        assertEquals("A", classA.getClassName());
        return classA;
    }

    private static List<String> classInitMessages(ReloadReport report) {
        List<String> messages = new ArrayList<>();
        for (Message message : report.getMessages()) {
            if (message.getLogger().equals(ClassInitPlugin.class.getName())) {
                messages.add(message.getLevel() + " " + message.getText());
            }
        }
        return messages;
    }

    @Test
    public void agentRedefinitionIncludesLoadedSubclass() throws Exception {
        start(null, "class A {} class B extends A {}");
        app.load("B");
        app.hotswap("class A { int i; int value() { return i; } }");
        ReloadReport report = report();
        assertEquals(report.toString(), State.FINISHED, report.getState());
        assertEquals(2, report.getClasses().size());
        assertTrue(report.getClasses().stream().anyMatch(c -> "B".equals(c.getClassName())));
        for (ClassReport c : report.getClasses()) {
            assertEquals(Source.AGENT, c.getSource());
            assertEquals(c.getClassName(), Status.REDEFINED, c.getStatus());
        }
    }

    @Test
    public void agentRedefinition() throws Exception {
        start("changed", "class A { static final List<String> CODES = new ArrayList<>(Arrays.asList(\"A\")); static int i = Integer.parseInt(\"1\"); static String s = CODES + \"\"; }");
        app.hotswap("class A { static final List<String> CODES = new ArrayList<>(Arrays.asList(\"A\", \"B\")); static int i = Integer.parseInt(\"1\"); static String s = CODES + \"\"; }");

        ReloadReport report = report();
        assertEquals(report.toString(), State.FINISHED, report.getState());
        ClassReport classA = classA(report);
        assertEquals(Source.AGENT, classA.getSource());
        assertEquals(Status.REDEFINED, classA.getStatus());
        assertTrue(report.getMessages().stream().anyMatch(message ->
                "Reloading classes [A] (autoHotswap)".equals(message.getText())));
        assertNull(classA.getError());
        ReloadReport.StaticFields staticFields = classA.getStaticFields();
        assertEquals("changed", staticFields.getMode());
        assertEquals(Arrays.asList("CODES"), staticFields.getReinitialized());
        assertEquals(Collections.emptyList(), staticFields.getNotReinitialized());
        assertEquals(Arrays.asList("s"), staticFields.getInitializedFromPreviousValues());
        assertEquals(Arrays.asList("RELOAD Static initializer of class A changed, fields reinitialized: [CODES],"
                + " fields initialized from the previous values: [s]."), classInitMessages(report));
    }

    @Test
    public void perClassPolicyAndRuntimeOverrideAreReported() throws Exception {
        start("new\nclassInit.staticFields.changed=A", "class A { static int i = 1; } class B { static int i = 1; }");
        app.load("B");
        app.hotswap("class A { static int i = 2; } class B { static int i = 2; }");
        ReloadReport first = report();
        assertEquals(2, app.get("A", "i"));
        assertEquals(1, app.get("B", "i"));
        assertEquals(2, first.getClasses().size());
        for (ClassReport clazz : first.getClasses()) {
            assertEquals("A".equals(clazz.getClassName()) ? "changed" : "new", clazz.getStaticFields().getMode());
        }

        since = first.getId();
        PluginManager manager = PluginManager.getInstance();
        manager.setStaticFieldPolicy("A", "all");
        try {
            app.set("A", "i", 42);
            app.debuggerHotswap("class A { static int i = 2; int value() { return i; } }");
            ReloadReport second = report();
            assertEquals("all", classA(second).getStaticFields().getMode());
            assertEquals(2, app.get("A", "i"));
            since = second.getId();
        } finally {
            manager.clearStaticFieldPolicy("A");
        }
        app.hotswap("class A { static int i = 3; }");
        assertEquals("changed", classA(report()).getStaticFields().getMode());
        assertEquals(3, app.get("A", "i"));
    }

    @Test
    public void allReportsFieldsEvenWhenOnlyAMethodChanges() throws Exception {
        start("all", "class A { static int i = 1; int value() { return 1; } }");
        app.set("A", "i", 42);
        app.hotswap("class A { static int i = 1; int value() { return 2; } }");

        ReloadReport report = report();
        assertEquals(1, app.get("A", "i"));
        assertTrue(classInitMessages(report).isEmpty());
        ReloadReport.StaticFields fields = classA(report).getStaticFields();
        assertNotNull(fields);
        assertEquals("all", fields.getMode());
        assertEquals(Collections.singletonList("i"), fields.getReinitialized());
    }

    @Test
    public void debuggerRedefinition() throws Exception {
        start(null, "class A { static List<String> l = Arrays.asList(\"1\"); }");
        app.debuggerHotswap("class A { static List<String> l = Arrays.asList(\"2\"); }");

        ReloadReport report = report();
        assertEquals(report.toString(), State.FINISHED, report.getState());
        ClassReport classA = classA(report);
        assertEquals(Source.EXTERNAL, classA.getSource());
        assertEquals(Status.REDEFINED, classA.getStatus());
        assertEquals("new", classA.getStaticFields().getMode());
        assertEquals(Arrays.asList("l"), classA.getStaticFields().getNotReinitialized());
        assertEquals(Arrays.asList("RELOAD Static initializer of class A changed, fields not reinitialized: [l]."),
                classInitMessages(report));
    }

    @Test
    public void rejectedAgentRedefinition() throws Exception {
        start(null, "class A { static List<String> l = Arrays.asList(\"1\"); }");
        byte[] bytecode = withFinalSuperclass(app.definitions("class A { static List<String> l = Arrays.asList(\"2\"); }").get(app.load("A")));
        app.rejected("A", () -> PluginManager.getInstance().hotswap(new HashMap<>(
                Collections.<Class<?>, byte[]>singletonMap(app.load("A"), bytecode))));

        ReloadReport report = report();
        assertEquals(report.toString(), State.FINISHED_WITH_ERRORS, report.getState());
        ClassReport classA = classA(report);
        assertEquals(Source.AGENT, classA.getSource());
        assertEquals(Status.REJECTED, classA.getStatus());
        assertNotNull(classA.getError());
        assertNull(classA.getStaticFields());
    }

    /**
     * JBR does not report the end of a rejected redefinition, the report must not wait for it.
     */
    @Test
    public void rejectedAgentRedefinitionIsReportedWithoutWaiting() throws Exception {
        start(null, "class A { static List<String> l = Arrays.asList(\"1\"); }");
        // from now on the scheduler expects JBR to report the end of a redefinition
        app.hotswap("class A { static List<String> l = Arrays.asList(\"2\"); }");
        since = report().getId();
        byte[] bytecode = withFinalSuperclass(app.definitions("class A { static List<String> l = Arrays.asList(\"3\"); }").get(app.load("A")));
        try {
            // not by App.rejected(), which tells the scheduler that the redefinition is over
            PluginManager.getInstance().hotswap(new HashMap<>(Collections.<Class<?>, byte[]>singletonMap(app.load("A"), bytecode)));
            fail("the redefinition should be rejected");
        } catch (IllegalStateException | LinkageError | InternalError expected) {
            // hotswap() wraps exceptions, but not errors
        }

        ReloadReport report = tracker().waitForReload(since, 5000);
        assertNotNull("The report waits for the end of the rejected redefinition", report);
        assertEquals(report.toString(), State.FINISHED_WITH_ERRORS, report.getState());
        assertEquals(Status.REJECTED, classA(report).getStatus());
        assertTrue("reloadFlag is not reset", app.waitForReload());
    }

    @Test
    public void rejectedDebuggerRedefinition() throws Exception {
        start(null, "class A { static List<String> l = Arrays.asList(\"1\"); }");
        byte[] bytecode = withFinalSuperclass(app.definitions("class A { static List<String> l = Arrays.asList(\"2\"); }").get(app.load("A")));
        boolean transformed = app.rejected("A", () -> PluginManager.getInstance().getInstrumentation().redefineClasses(
                new ClassDefinition(app.load("A"), bytecode)));
        if (!transformed) {
            // DCEVM 11 rejects the class before it passes it to the transformers, HotswapAgent does not see the redefinition
            assertFalse(tracker().isReloading());
            assertEquals(Collections.emptyList(), tracker().getReloads(since));
            return;
        }

        ReloadReport report = report();
        assertEquals(report.toString(), State.FINISHED_WITH_ERRORS, report.getState());
        ClassReport classA = classA(report);
        assertEquals(Source.EXTERNAL, classA.getSource());
        assertEquals(Status.REJECTED, classA.getStatus());
        assertNull(classA.getError());
    }

    private static byte[] withFinalSuperclass(byte[] bytecode) throws Exception {
        ClassFile classFile = new ClassFile(new DataInputStream(new ByteArrayInputStream(bytecode)));
        classFile.setSuperclass("java.lang.String");
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        classFile.write(new DataOutputStream(output));
        return output.toByteArray();
    }
}
