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
package org.hotswap.agent.reload;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import org.hotswap.agent.command.Command;
import org.hotswap.agent.command.Scheduler;
import org.hotswap.agent.command.impl.SchedulerImpl;
import org.hotswap.agent.logging.AgentLogger.Level;
import org.hotswap.agent.reload.ReloadReport.ClassReport;
import org.hotswap.agent.reload.ReloadReport.ClassReport.Source;
import org.hotswap.agent.reload.ReloadReport.ClassReport.Status;
import org.hotswap.agent.reload.ReloadReport.Message;
import org.hotswap.agent.reload.ReloadReport.State;
import org.junit.Test;

public class ReloadTrackerTest {

    // Advance the clock only when a test needs to trigger a timeout.
    private volatile long time = 1;
    private final ReloadTracker tracker = new ReloadTracker(0) {
        @Override
        long now() {
            return time;
        }
    };

    private static class Sample {
    }

    private void reload(Class<?> clazz, Throwable error) {
        tracker.agentRedefinitionStarted();
        tracker.agentRedefinitionFinished(Collections.<Class<?>>singletonList(clazz), error);
        assertTrue(tracker.update(tracker.getChangeCount(), true, () -> "nothing"));
    }

    @Test
    public void nothingIsRecordedOutsideOfReload() {
        tracker.logged(getClass(), Level.ERROR, "error", null);
        assertFalse(tracker.isReloading());
        assertTrue(tracker.update(tracker.getChangeCount(), true, () -> "nothing"));
        assertNull(tracker.getLast());
        assertNull(tracker.getCurrent());
        assertEquals(Collections.emptyList(), tracker.getReloads(0));
    }

    @Test
    public void agentRedefinition() {
        tracker.agentRedefinitionStarted();
        assertTrue(tracker.isReloading());
        tracker.logged(getClass(), Level.RELOAD, "Reloaded {} and {}", null, "A", "B");
        tracker.logged(getClass(), Level.INFO, "not recorded", null);
        tracker.agentRedefinitionFinished(Collections.<Class<?>>singletonList(Sample.class), null);
        tracker.staticFields(Sample.class.getClassLoader(), Sample.class.getName(), "changed", Arrays.asList("A"),
                Arrays.asList("B"), Arrays.asList("C"));
        assertEquals(State.IN_PROGRESS, tracker.getCurrent().getState());
        assertFalse(tracker.update(tracker.getChangeCount(), false, () -> "commands"));
        assertTrue(tracker.update(tracker.getChangeCount(), true, () -> "nothing"));
        assertFalse(tracker.isReloading());

        ReloadReport report = tracker.getLast();
        assertEquals(1, report.getId());
        assertEquals(State.FINISHED, report.getState());
        assertTrue(report.getEndTime() >= report.getStartTime());
        assertEquals(1, report.getClasses().size());
        ClassReport sample = report.getClasses().get(0);
        assertEquals(Sample.class.getName(), sample.getClassName());
        assertTrue(sample.getClassLoader().startsWith(Sample.class.getClassLoader().getClass().getName() + "@"));
        assertEquals(Source.AGENT, sample.getSource());
        assertEquals(Status.REDEFINED, sample.getStatus());
        assertNull(sample.getError());
        assertEquals("changed", sample.getStaticFields().getMode());
        assertEquals(Arrays.asList("A"), sample.getStaticFields().getReinitialized());
        assertEquals(Arrays.asList("B"), sample.getStaticFields().getNotReinitialized());
        assertEquals(Arrays.asList("C"), sample.getStaticFields().getInitializedFromPreviousValues());
        assertEquals(1, report.getMessages().size());
        Message message = report.getMessages().get(0);
        assertEquals("RELOAD", message.getLevel());
        assertEquals(getClass().getName(), message.getLogger());
        assertEquals("Reloaded A and B", message.getText());
        assertNull(message.getThrowable());
    }

    @Test
    public void nestedAgentRedefinitionKeepsTheOuterResult() {
        tracker.agentRedefinitionStarted();
        tracker.redefining(Sample.class.getClassLoader(), Sample.class);
        tracker.agentRedefinitionStarted();
        tracker.agentRedefinitionFinished(Collections.singletonList(String.class), null);
        tracker.agentRedefinitionFinished(Collections.singletonList(Sample.class), new LinkageError("outer"));

        assertTrue(tracker.update(tracker.getChangeCount(), true, () -> "nothing"));
        ReloadReport report = tracker.getLast();
        assertEquals(State.FINISHED_WITH_ERRORS, report.getState());
        assertEquals(2, report.getClasses().size());
        assertEquals(Status.REJECTED, report.getClasses().get(0).getStatus());
        assertEquals(Status.REDEFINED, report.getClasses().get(1).getStatus());
    }

    @Test
    public void rejectedRedefinition() {
        reload(Sample.class, new UnsupportedOperationException("class redefinition failed"));
        ReloadReport report = tracker.getLast();
        assertEquals(State.FINISHED_WITH_ERRORS, report.getState());
        ClassReport sample = report.getClasses().get(0);
        assertEquals(Status.REJECTED, sample.getStatus());
        assertEquals("java.lang.UnsupportedOperationException: class redefinition failed", sample.getError());
    }

    @Test
    public void loggedError() {
        tracker.agentRedefinitionStarted();
        tracker.logged(getClass(), Level.ERROR, "Failed", new IllegalStateException("broken"));
        tracker.agentRedefinitionFinished(Collections.<Class<?>>singletonList(Sample.class), null);
        assertTrue(tracker.update(tracker.getChangeCount(), true, () -> "nothing"));
        ReloadReport report = tracker.getLast();
        assertEquals(State.FINISHED_WITH_ERRORS, report.getState());
        assertEquals(Status.REDEFINED, report.getClasses().get(0).getStatus());
        assertEquals("java.lang.IllegalStateException: broken", report.getMessages().get(0).getThrowable());
    }

    @Test
    public void reloadDoesNotFinishAfterChangeTheSchedulerDidNotSee() {
        tracker.agentRedefinitionStarted();
        int changeCount = tracker.getChangeCount();
        tracker.commandScheduled();
        assertFalse(tracker.update(changeCount, true, () -> "nothing"));
        changeCount = tracker.getChangeCount();
        tracker.agentRedefinitionFinished(Collections.<Class<?>>singletonList(Sample.class), null);
        assertFalse(tracker.update(changeCount, true, () -> "nothing"));
        assertTrue(tracker.update(tracker.getChangeCount(), true, () -> "nothing"));
    }

    @Test
    public void reloadTakingTooLongIsTimedOut() throws Exception {
        tracker.agentRedefinitionStarted();
        tracker.logged(getClass(), Level.ERROR, "error", null);
        time++;
        assertTrue(tracker.update(tracker.getChangeCount(), false, () -> "commands [Refresh]"));
        ReloadReport report = tracker.getLast();
        assertEquals(State.TIMED_OUT, report.getState());
        assertEquals("error", report.getMessages().get(0).getText());
        Message message = report.getMessages().get(1);
        assertEquals("WARNING", message.getLevel());
        assertEquals("Reload not finished after 0 ms, waiting for commands [Refresh]", message.getText());
    }

    @Test
    public void schedulerDoesNotCallApplicationClassLoader() {
        ClassLoader loader = new ClassLoader() {
            @Override
            public Class<?> loadClass(String name) {
                throw new AssertionError("Scheduler tried to load " + name);
            }
        };
        tracker.redefining(loader, Sample.class);
        time++;
        assertTrue(tracker.update(tracker.getChangeCount(), false, () -> "the redefinition"));
        assertEquals(State.TIMED_OUT, tracker.getLast().getState());
    }

    @Test
    public void timedOutExecutionDoesNotHoldUpTheNextReload() throws Exception {
        Scheduler scheduler = new SchedulerImpl(false, tracker);
        CountDownLatch first = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        CountDownLatch second = new CountDownLatch(1);
        AtomicInteger executions = new AtomicInteger();
        Command command = () -> {
            if (executions.incrementAndGet() == 1) {
                first.countDown();
                try {
                    release.await();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            } else {
                second.countDown();
            }
        };
        try {
            tracker.agentRedefinitionStarted();
            scheduler.scheduleCommand(command, 0);
            tracker.agentRedefinitionFinished(Collections.singletonList(Sample.class), null);
            scheduler.run();
            assertTrue(first.await(5, TimeUnit.SECONDS));
            time++;
            assertEquals(State.TIMED_OUT, tracker.waitForReload(0, 5000).getState());

            scheduler.onRedefinitionStepStarted();
            tracker.agentRedefinitionStarted();
            scheduler.scheduleCommand(command, 0, Scheduler.DuplicateSheduleBehaviour.RUN_DUPLICATE);
            tracker.agentRedefinitionFinished(Collections.singletonList(Sample.class), null);
            scheduler.onRedefinitionStepFinished();
            assertTrue(second.await(5, TimeUnit.SECONDS));
            assertEquals(State.FINISHED, tracker.waitForReload(1, 5000).getState());
        } finally {
            release.countDown();
            scheduler.stop();
        }
    }

    @Test
    public void lateAgentResultUpdatesTheTimedOutReport() throws Exception {
        tracker.agentRedefinitionStarted();
        tracker.redefining(Sample.class.getClassLoader(), Sample.class);
        time++;
        assertTrue(tracker.update(tracker.getChangeCount(), false, () -> "the redefinition"));
        ReloadReport original = tracker.getLast();
        assertEquals(State.TIMED_OUT, original.getState());

        tracker.agentRedefinitionFinished(Collections.<Class<?>>singletonList(Sample.class),
                new UnsupportedOperationException("rejected"));
        assertFalse(tracker.isReloading());
        assertEquals(1, tracker.getReloads(0).size());
        ReloadReport updated = tracker.waitForReload(0, 0);
        assertEquals(Status.UNKNOWN, original.getClasses().get(0).getStatus());
        assertEquals(original.getId(), updated.getId());
        assertEquals(original.getEndTime(), updated.getEndTime());
        assertEquals(State.TIMED_OUT, updated.getState());
        assertEquals(original.getMessages(), updated.getMessages());
        ClassReport sample = updated.getClasses().get(0);
        assertEquals(Source.AGENT, sample.getSource());
        assertEquals(Status.REJECTED, sample.getStatus());
        assertEquals("java.lang.UnsupportedOperationException: rejected", sample.getError());
    }

    @Test
    public void lateAgentResultDoesNotChangeTheNextReload() throws Exception {
        tracker.agentRedefinitionStarted();
        time++;
        assertTrue(tracker.update(tracker.getChangeCount(), false, () -> "the redefinition"));
        // A debugger starts another reload while the agent is still waiting for the JVM.
        Thread debugger = new Thread(() -> tracker.redefining(null, String.class));
        debugger.start();
        debugger.join();
        tracker.agentRedefinitionFinished(Collections.singletonList(Sample.class), null);

        assertEquals(Status.REDEFINED, tracker.getLast().getClasses().get(0).getStatus());
        ReloadReport current = tracker.getCurrent();
        assertEquals(2, current.getId());
        assertEquals(1, current.getClasses().size());
        assertEquals(String.class.getName(), current.getClasses().get(0).getClassName());
    }

    @Test
    public void loggedMessageCannotMoveToAnotherReloadDuringFormatting() {
        tracker.agentRedefinitionStarted();
        tracker.logged(getClass(), Level.ERROR, "Failed {}", null, new Object() {
            @Override
            public String toString() {
                assertTrue(tracker.update(tracker.getChangeCount(), true, () -> "nothing"));
                tracker.agentRedefinitionStarted();
                return "in the first reload";
            }
        });
        assertTrue(tracker.update(tracker.getChangeCount(), true, () -> "nothing"));
        assertEquals(2, tracker.getLast().getId());
        assertEquals(State.FINISHED, tracker.getLast().getState());
        assertTrue(tracker.getLast().getMessages().isEmpty());
    }

    @Test
    public void lastReloadsAreKept() {
        for (int i = 0; i < ReloadTracker.HISTORY + 5; i++) {
            reload(Sample.class, null);
        }
        List<ReloadReport> reloads = tracker.getReloads(0);
        assertEquals(ReloadTracker.HISTORY, reloads.size());
        assertEquals(6, reloads.get(0).getId());
        assertEquals(ReloadTracker.HISTORY + 5, tracker.getLast().getId());
        List<Long> ids = new ArrayList<>();
        for (ReloadReport report : tracker.getReloads(ReloadTracker.HISTORY + 3)) {
            ids.add(report.getId());
        }
        assertEquals(Arrays.asList(24L, 25L), ids);
    }

    @Test
    public void tooManyMessages() {
        tracker.agentRedefinitionStarted();
        for (int i = 0; i < ReloadTracker.MAX_MESSAGES + 3; i++) {
            tracker.logged(getClass(), Level.WARNING, "warning {}", null, i);
        }
        assertTrue(tracker.update(tracker.getChangeCount(), true, () -> "nothing"));
        assertEquals(ReloadTracker.MAX_MESSAGES, tracker.getLast().getMessages().size());
        assertEquals(3, tracker.getLast().getDroppedMessages());
    }

    @Test
    public void errorIsKeptWhenThereAreTooManyMessages() {
        tracker.agentRedefinitionStarted();
        tracker.logged(getClass(), Level.WARNING, "warning", null);
        for (int i = 1; i < ReloadTracker.MAX_MESSAGES; i++) {
            tracker.logged(getClass(), Level.RELOAD, "reload {}", null, i);
        }
        tracker.logged(getClass(), Level.ERROR, "error", null);
        assertTrue(tracker.update(tracker.getChangeCount(), true, () -> "nothing"));

        ReloadReport report = tracker.getLast();
        assertEquals(State.FINISHED_WITH_ERRORS, report.getState());
        List<Message> messages = report.getMessages();
        assertEquals(ReloadTracker.MAX_MESSAGES, messages.size());
        assertEquals(1, report.getDroppedMessages());
        // the oldest message of the lowest level is dropped
        assertEquals("warning", messages.get(0).getText());
        assertEquals("reload 2", messages.get(1).getText());
        assertEquals("error", messages.get(messages.size() - 1).getText());
    }

    @Test
    public void reasonOfTimeoutIsKeptWhenThereAreTooManyMessages() throws Exception {
        tracker.agentRedefinitionStarted();
        for (int i = 0; i < ReloadTracker.MAX_MESSAGES; i++) {
            tracker.logged(getClass(), Level.RELOAD, "reload {}", null, i);
        }
        time++;
        assertTrue(tracker.update(tracker.getChangeCount(), false, () -> "commands [Refresh]"));

        ReloadReport report = tracker.getLast();
        assertEquals(State.TIMED_OUT, report.getState());
        List<Message> messages = report.getMessages();
        assertEquals(ReloadTracker.MAX_MESSAGES, messages.size());
        assertEquals(1, report.getDroppedMessages());
        assertEquals("Reload not finished after 0 ms, waiting for commands [Refresh]", messages.get(messages.size() - 1).getText());
    }

    @Test
    public void timeoutReasonReplacesTheOldestErrorWhenOnlyErrorsAreLeft() {
        tracker.agentRedefinitionStarted();
        for (int i = 0; i < ReloadTracker.MAX_MESSAGES; i++) {
            tracker.logged(getClass(), Level.ERROR, "error {}", null, i);
        }
        time++;
        assertTrue(tracker.update(tracker.getChangeCount(), false, () -> "the redefinition"));
        ReloadReport report = tracker.getLast();
        List<Message> messages = report.getMessages();
        assertEquals(ReloadTracker.MAX_MESSAGES, messages.size());
        assertEquals(1, report.getDroppedMessages());
        assertEquals("error 1", messages.get(0).getText());
        assertTrue(messages.get(messages.size() - 1).getText().endsWith("waiting for the redefinition"));
    }

    @Test
    public void tooManyErrors() {
        tracker.agentRedefinitionStarted();
        tracker.logged(getClass(), Level.WARNING, "warning", null);
        for (int i = 0; i < ReloadTracker.MAX_MESSAGES + 3; i++) {
            tracker.logged(getClass(), Level.ERROR, "error {}", null, i);
        }
        assertTrue(tracker.update(tracker.getChangeCount(), true, () -> "nothing"));
        List<Message> messages = tracker.getLast().getMessages();
        assertEquals(ReloadTracker.MAX_MESSAGES, messages.size());
        assertEquals(4, tracker.getLast().getDroppedMessages());
        assertEquals("error 0", messages.get(0).getText());
    }

    @Test
    public void waitForReload() throws Exception {
        assertNull(tracker.waitForReload(0, 50));
        Thread thread = new Thread(() -> {
            try {
                Thread.sleep(200);
            } catch (InterruptedException e) {
                return;
            }
            reload(Sample.class, null);
            reload(Sample.class, null);
        });
        thread.start();
        ReloadReport report = tracker.waitForReload(0, 10000);
        thread.join();
        assertEquals(1, report.getId());
        assertSame(report, tracker.waitForReload(0, 0));
        assertEquals(2, tracker.waitForReload(1, 0).getId());
        assertNull(tracker.waitForReload(2, 0));
    }
}
