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
package org.hotswap.agent.command.impl;

import org.hotswap.agent.command.Command;
import org.hotswap.agent.command.CommandExecutionListener;
import org.hotswap.agent.command.ReflectionCommand;
import org.hotswap.agent.command.Scheduler;
import org.hotswap.agent.logging.AgentLogger;
import org.hotswap.agent.reload.ReloadReport;
import org.hotswap.agent.reload.ReloadTracker;
import org.hotswap.agent.util.test.WaitHelper;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import java.io.IOException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;

import static junit.framework.TestCase.assertTrue;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;

/**
 * @author Jiri Bubnik
 */
public class SchedulerImplTest {
    Scheduler scheduler;
    ReflectionCommand command = new ReflectionCommand(new Object(), SchedulerImplTest.class.getName(), "commandMethod", getClass().getClassLoader());

    @Before
    public void setup() throws IOException {
        scheduler = new SchedulerImpl(false);
        scheduler.run();
    }

    @After
    public void tearDown() {
        scheduler.stop();
    }

    // method called by command - return classNameRegexp should be checked in callback listener
    @SuppressWarnings("UnusedDeclaration")
    public static boolean commandMethod() {
        return true;
    }

    @Test
    public void testScheduleCommand() throws Exception {
        final WaitHelper.ResultHolder resultHolder = new WaitHelper.ResultHolder();
        command.setCommandExecutionListener(new CommandExecutionListener() {
            @Override
            public void commandExecuted(Object result) {
                assertNotNull("Command result not null", result);
                assertTrue("Command result true", result instanceof Boolean && ((Boolean) result));
                resultHolder.result = true;
            }
        });

        scheduler.scheduleCommand(command);

        assertTrue("Event listener not called", WaitHelper.waitForResult(resultHolder));
    }

    @Test
    public void commandWaitsForTheEndOfRedefinition() throws Exception {
        final WaitHelper.ResultHolder resultHolder = new WaitHelper.ResultHolder();
        command.setCommandExecutionListener(result -> resultHolder.result = true);

        scheduler.onRedefinitionStepStarted();
        scheduler.scheduleCommandOnClassesRedefinedOrTimeout(command, 0);
        Thread.sleep(500);
        assertFalse("Command executed during the redefinition", resultHolder.result);

        scheduler.onRedefinitionStepFinished();
        assertTrue("Command not executed after the redefinition", WaitHelper.waitForResult(resultHolder));
    }

    @Test
    public void commandWaitsForTheRedefinitionReportedByJvm() throws Exception {
        scheduler.stop();
        scheduler = new SchedulerImpl(true);
        scheduler.run();
        scheduler.onClassesRedefined();
        final WaitHelper.ResultHolder resultHolder = new WaitHelper.ResultHolder();
        command.setCommandExecutionListener(result -> resultHolder.result = true);

        scheduler.onRedefinitionStepStarted();
        scheduler.scheduleCommandOnClassesRedefinedOrTimeout(command, 0);
        scheduler.onRedefinitionStepFinished();
        Thread.sleep(500);
        assertFalse("Command executed during the redefinition", resultHolder.result);

        scheduler.onClassesRedefined();
        assertTrue("Command not executed after the redefinition", WaitHelper.waitForResult(resultHolder));
    }

    @Test
    public void commandDoesNotWaitForTheEndOfRejectedRedefinition() throws Exception {
        scheduler.stop();
        scheduler = new SchedulerImpl(true);
        scheduler.run();
        scheduler.onClassesRedefined();
        final WaitHelper.ResultHolder resultHolder = new WaitHelper.ResultHolder();
        command.setCommandExecutionListener(result -> resultHolder.result = true);

        scheduler.onRedefinitionStepStarted();
        scheduler.scheduleCommandOnClassesRedefinedOrTimeout(command, 0);
        scheduler.onRedefinitionStepFinished();
        scheduler.onRedefinitionRejected();

        assertTrue("Command waits for the end of the rejected redefinition", WaitHelper.waitForResult(resultHolder, 5000));
    }

    @Test
    public void reloadFinishesAfterTheCommandsScheduledDuringIt() throws Exception {
        ReloadTracker tracker = new ReloadTracker();
        scheduler.stop();
        scheduler = new SchedulerImpl(false, tracker);
        scheduler.run();
        final CountDownLatch started = new CountDownLatch(1);
        final CountDownLatch release = new CountDownLatch(1);

        scheduler.onRedefinitionStepStarted();
        tracker.agentRedefinitionStarted();
        scheduler.scheduleCommandOnClassesRedefinedOrTimeout(() -> {
            started.countDown();
            try {
                release.await();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }, 0);
        Thread.sleep(500);
        assertNull("Reload finished during the redefinition", tracker.waitForReload(0, 0));

        scheduler.onRedefinitionStepFinished();
        assertTrue("Command not executed", started.await(5, TimeUnit.SECONDS));
        assertNull("Reload finished before the command", tracker.waitForReload(0, 500));

        release.countDown();
        assertNotNull("Reload not finished after the command", tracker.waitForReload(0, 5000));
    }

    @Test
    public void commandScheduledJustAfterReloadFinishesBelongsToTheNextReload() throws Exception {
        scheduler.stop();
        CountDownLatch executed = new CountDownLatch(1);
        ReloadTracker tracker = new ReloadTracker() {
            @Override
            public boolean update(int changeCount, boolean idle, Supplier<String> waitingFor) {
                boolean finished = super.update(changeCount, idle, waitingFor);
                if (finished && getLast().getId() == 1) {
                    // Between finishing the first report and returning to the scheduler.
                    agentRedefinitionStarted();
                    scheduler.scheduleCommandOnClassesRedefinedOrTimeout(executed::countDown, 60000);
                }
                return finished;
            }
        };
        scheduler = new SchedulerImpl(true, tracker);
        tracker.agentRedefinitionStarted();
        scheduler.run();
        assertNotNull(tracker.waitForReload(0, 5000));
        assertNull("Second reload finished with a queued command", tracker.waitForReload(1, 500));
        scheduler.onClassesRedefined();
        assertTrue(executed.await(5, TimeUnit.SECONDS));
        assertNotNull(tracker.waitForReload(1, 5000));
    }

    @Test
    public void exceptionOfCommandIsInTheReport() throws Exception {
        ReloadTracker tracker = new ReloadTracker();
        scheduler.stop();
        scheduler = new SchedulerImpl(false, tracker);
        AgentLogger.setListener(tracker);
        try {
            tracker.agentRedefinitionStarted();
            scheduler.scheduleCommand(() -> {
                throw new IllegalStateException("failing command");
            }, 0);
            // not before the command is scheduled, the reload would finish without it
            scheduler.run();
            ReloadReport report = tracker.waitForReload(0, 5000);

            assertNotNull("Reload not finished", report);
            assertEquals(ReloadReport.State.FINISHED_WITH_ERRORS, report.getState());
            assertEquals(1, report.getMessages().size());
            assertEquals("java.lang.IllegalStateException: failing command", report.getMessages().get(0).getThrowable());
        } finally {
            AgentLogger.setListener(null);
        }
    }

    @Test
    public void reloadWaitsForEachExecutionOfDuplicateCommand() throws Exception {
        ReloadTracker tracker = new ReloadTracker();
        scheduler.stop();
        scheduler = new SchedulerImpl(false, tracker);
        final AtomicInteger executions = new AtomicInteger();
        final CountDownLatch firstStarted = new CountDownLatch(1);
        final CountDownLatch secondStarted = new CountDownLatch(1);
        final CountDownLatch release = new CountDownLatch(1);
        Command duplicate = () -> {
            if (executions.getAndIncrement() > 0) {
                secondStarted.countDown();
                return;
            }
            firstStarted.countDown();
            try {
                release.await();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        };

        tracker.agentRedefinitionStarted();
        scheduler.scheduleCommand(duplicate, 0);
        // not before the command is scheduled, the reload would finish without it
        scheduler.run();
        assertTrue("Command not executed", firstStarted.await(5, TimeUnit.SECONDS));
        scheduler.scheduleCommand(duplicate, 0, Scheduler.DuplicateSheduleBehaviour.RUN_DUPLICATE);
        assertTrue("Duplicate not executed", secondStarted.await(5, TimeUnit.SECONDS));
        assertNull("Reload finished before the first execution", tracker.waitForReload(0, 700));

        release.countDown();
        assertNotNull("Reload not finished after the commands", tracker.waitForReload(0, 5000));
    }

    @Test
    public void commandIsExecutedAfterItsThreadFailedToStart() throws Exception {
        final AtomicInteger failures = new AtomicInteger(2);
        runSchedulerFailingToStartThreads(false, failures);
        final WaitHelper.ResultHolder resultHolder = new WaitHelper.ResultHolder();
        command.setCommandExecutionListener(result -> resultHolder.result = true);

        scheduler.scheduleCommand(command, 0);

        assertTrue("Command not executed", WaitHelper.waitForResult(resultHolder, 5000));
        assertTrue("The thread did not fail to start", failures.get() < 0);
    }

    @Test
    public void commandDoesNotWaitForTimeoutAfterItsThreadFailedToStartOnClassesRedefined() throws Exception {
        final AtomicInteger failures = new AtomicInteger(1);
        runSchedulerFailingToStartThreads(true, failures);
        final WaitHelper.ResultHolder resultHolder = new WaitHelper.ResultHolder();
        command.setCommandExecutionListener(result -> resultHolder.result = true);

        scheduler.scheduleCommandOnClassesRedefinedOrTimeout(command, 3000);
        scheduler.onClassesRedefined();

        assertTrue("The thread did not fail to start", failures.get() < 1);
        assertTrue("Command waited for its timeout", WaitHelper.waitForResult(resultHolder, 1000));
    }

    private void runSchedulerFailingToStartThreads(boolean isOnClsRedefinedSupported, final AtomicInteger failures) {
        scheduler.stop();
        scheduler = new SchedulerImpl(isOnClsRedefinedSupported) {
            @Override
            void start(CommandExecutor executor) {
                if (failures.getAndDecrement() > 0) {
                    throw new OutOfMemoryError("unable to create native thread");
                }
                super.start(executor);
            }
        };
        scheduler.run();
    }
}
