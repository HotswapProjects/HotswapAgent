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

import org.hotswap.agent.annotation.handler.WatchEventCommand;
import org.hotswap.agent.command.Command;
import org.hotswap.agent.command.MergeableCommand;
import org.hotswap.agent.command.Scheduler;
import org.hotswap.agent.logging.AgentLogger;
import org.hotswap.agent.reload.ReloadTracker;

import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;

/**
 * Default command scheduler implementation.
 *
 * @author Jiri Bubnik
 */
public class SchedulerImpl implements Scheduler {
    private static AgentLogger LOGGER = AgentLogger.getLogger(SchedulerImpl.class);

    int DEFAULT_SCHEDULING_TIMEOUT = 100;

    // TODO : Some commands must be executed in the order in which they are put to scheduler. Therefore
    //        there could be a LinkedHashMap and CommandExecutor should be singleton for commands that
    //        must be executed in order. There is an issue related to this problem
    //        https://github.com/HotswapProjects/HotswapAgent/issues/39  which requires concurrent using
    final Map<Command, ScheduleCommandConfig> scheduledCommands = new ConcurrentHashMap<>();
    // the number of running executions of each command, more than one with RUN_DUPLICATE
    final Map<Command, Integer> runningCommands = new ConcurrentHashMap<>();

    final boolean isOnClsRedefinedSupported;

    // a redefinition, the end of which the JVM does not report, is supposed to be finished after this time
    private static final int REDEFINITION_TIMEOUT = 10000;

    // a reload is finished when no redefinition step ran for this time, the steps of one redefinition follow each other
    private static final int RELOAD_QUIET_TIME = 200;

    // null if the reloads are not tracked
    private final ReloadTracker reloadTracker;

    // Track individual submissions: equal commands can run concurrently in different reloads.
    // The scheduler adds entries under scheduledCommands, executor threads remove them on completion.
    private final Map<ScheduleCommandConfig, Command> reloadCommands = new ConcurrentHashMap<>();

    private static final long REGISTRATION_INTERVAL = 3000;
    private BooleanSupplier registerManagement;
    private long nextRegistration;

    private boolean threadStartFailed;

    private final AtomicInteger redefinitionSteps = new AtomicInteger();
    private volatile long redefinitionStepFinished;
    // JBR reports the end of a redefinition only with the enhanced class redefinition
    private volatile boolean redefinitionReported;
    private volatile long redefinitionEndExpected;
    Thread runner;
    volatile boolean stopped;

    public SchedulerImpl(boolean isOnClsRedefinedSupported) {
        this(isOnClsRedefinedSupported, null);
    }

    public SchedulerImpl(boolean isOnClsRedefinedSupported, ReloadTracker reloadTracker) {
        this(isOnClsRedefinedSupported, reloadTracker, null);
    }

    public SchedulerImpl(boolean isOnClsRedefinedSupported, ReloadTracker reloadTracker, BooleanSupplier registerManagement) {
        this.registerManagement = registerManagement;
        this.nextRegistration = System.currentTimeMillis() + REGISTRATION_INTERVAL;
        this.isOnClsRedefinedSupported = isOnClsRedefinedSupported;
        this.reloadTracker = reloadTracker;
    }

    @Override
    public void scheduleCommand(Command command) {
        scheduleCommand(command, DEFAULT_SCHEDULING_TIMEOUT);
    }

    @Override
    public void scheduleCommand(Command command, int timeout) {
        scheduleCommand(command, timeout, DuplicateSheduleBehaviour.WAIT_AND_RUN_AFTER);
    }

    @Override
    public void scheduleCommand(Command command, int timeout, DuplicateSheduleBehaviour behaviour) {
        doScheduleCommand(command, timeout, behaviour, false);
    }

    @Override
    public void scheduleCommandOnClassesRedefinedOrTimeout(Command command, int timeout) {
        scheduleCommandOnClassesRedefinedOrTimeout(command, timeout, DuplicateSheduleBehaviour.WAIT_AND_RUN_AFTER);
    }

    @Override
    public void scheduleCommandOnClassesRedefinedOrTimeout(Command command, int timeout, DuplicateSheduleBehaviour behaviour) {
        doScheduleCommand(command, timeout, behaviour, true);
    }

    public void doScheduleCommand(Command command, int timeout, DuplicateSheduleBehaviour behaviour, boolean isOnClassRedefined) {
        synchronized (scheduledCommands) {
            Command targetCommand = command;
            if ((command instanceof MergeableCommand) && scheduledCommands.containsKey(command)) {
                // get existing equals command and merge it
                for (Command scheduledCommand : scheduledCommands.keySet()) {
                    if (command.equals(scheduledCommand)) {
                        targetCommand = ((MergeableCommand) scheduledCommand).merge(command);
                        break;
                    }
                }
            }

            // map may already contain equals command, put will replace it and reset timer
            long reloadId = reloadTracker == null ? 0 : reloadTracker.commandScheduled();
            ScheduleCommandConfig config = new ScheduleCommandConfig(timeout, behaviour, isOnClassRedefined, reloadId);
            ScheduleCommandConfig previous = scheduledCommands.put(targetCommand, config);
            if (previous != null) {
                reloadCommands.remove(previous);
            }
            if (reloadId != 0) {
                reloadCommands.put(config, targetCommand);
            }
            LOGGER.trace("{} scheduled for execution in {}ms", targetCommand, timeout);
        }
    }

    /**
     * One cycle of the scheduler agent. Process all commands which are not currently
     * running and time lower than current milliseconds.
     *
     * @return true if the agent should continue (false for fatal error)
     */
    private boolean processCommands() {
        Long currentTime = System.currentTimeMillis();
        // false after a thread was not started, the other commands wait for the next cycle then
        boolean canStart = true;
        synchronized (scheduledCommands) {
            for (Iterator<Map.Entry<Command, ScheduleCommandConfig>> it = scheduledCommands.entrySet().iterator(); it.hasNext(); ) {
                Map.Entry<Command, ScheduleCommandConfig> entry = it.next();
                ScheduleCommandConfig config = entry.getValue();
                Command command = entry.getKey();

                // if timeout
                if (config.classesRedefined
                        || config.getTime() < currentTime && !isRedefining(config, currentTime)) {
                    // command is currently running
                    if (runningCommands.containsKey(command)) {
                        if (config.getBehaviour().equals(DuplicateSheduleBehaviour.SKIP)) {
                            LOGGER.debug("Skipping duplicate running command {}", command);
                            reloadCommands.remove(config);
                            it.remove();
                        } else if (config.getBehaviour().equals(DuplicateSheduleBehaviour.RUN_DUPLICATE)) {
                            canStart = canStart && executeCommand(command, config);
                            if (canStart) {
                                it.remove();
                            }
                        }
                    } else {
                        canStart = canStart && executeCommand(command, config);
                        if (canStart) {
                            it.remove();
                        }
                    }
                }
            }
        }

        return true;
    }

    /**
     * Finish the reload in progress if no redefinition runs and no command scheduled during it is pending.
     */
    private void updateReload() {
        if (reloadTracker == null) {
            return;
        }
        // before the checks, the reload does not finish if a redefinition starts or a command is scheduled after them
        int changeCount = reloadTracker.getChangeCount();
        final long currentTime = System.currentTimeMillis();
        boolean idle;
        synchronized (scheduledCommands) {
            long reloadId = reloadTracker.getCurrentId();
            // A timed-out execution can still be running. Never clear commands after update(), as the
            // next reload may already have scheduled its first command by then.
            reloadCommands.keySet().removeIf(config -> config.reloadId != reloadId);
            if (reloadId == 0) {
                return;
            }
            idle = reloadCommands.isEmpty() && !isRedefining(currentTime, RELOAD_QUIET_TIME);
        }
        reloadTracker.update(changeCount, idle, () -> isRedefining(currentTime, RELOAD_QUIET_TIME)
                ? "the redefinition" : "commands " + reloadCommands.values());
    }

    private boolean isRedefining(ScheduleCommandConfig config, long currentTime) {
        return config.isOnClassRedefined && isRedefining(currentTime, config.timeout);
    }

    private boolean isRedefining(long currentTime, int quietTime) {
        return redefinitionSteps.get() > 0 || currentTime < redefinitionEndExpected
                || currentTime <= redefinitionStepFinished + quietTime;
    }

    /**
     * Execute this command in a separate thread.
     *
     * @param command the command to execute
     * @param config  this submission of the command
     * @return false if the thread was not started, the command has to wait for the next cycle
     */
    private boolean executeCommand(Command command, ScheduleCommandConfig config) {
        boolean added = false;
        try {
            runningCommands.merge(command, 1, Integer::sum);
            added = true;
            start(new CommandExecutor(command) {
                @Override
                public void finished() {
                    executionFinished(command);
                    reloadCommands.remove(config);
                }
            });
        } catch (Throwable t) {
            // e.g. OutOfMemoryError: unable to create native thread, it must not stop the scheduler
            if (added) {
                executionFinished(command);
            }
            LOGGER.log(threadStartFailed ? AgentLogger.Level.DEBUG : AgentLogger.Level.ERROR,
                    "Unable to start the thread of {}, the command stays scheduled", t, command);
            threadStartFailed = true;
            return false;
        }
        threadStartFailed = false;
        if (command instanceof WatchEventCommand)
            LOGGER.trace("Executing {}", command); // too much output for debug
        else
            LOGGER.debug("Executing {}", command);
        return true;
    }

    private void executionFinished(Command command) {
        runningCommands.computeIfPresent(command, (key, executions) -> executions > 1 ? executions - 1 : null);
    }

    void start(CommandExecutor executor) {
        executor.start();
    }

    private void registerManagementIfReady() {
        if (registerManagement == null || System.currentTimeMillis() < nextRegistration) {
            return;
        }
        nextRegistration = System.currentTimeMillis() + REGISTRATION_INTERVAL;
        try {
            if (registerManagement.getAsBoolean()) {
                registerManagement = null;
            }
        } catch (RuntimeException | LinkageError e) {
            // java.management may be absent from a custom runtime.
            registerManagement = null;
            LOGGER.warning("Cannot register the HotswapAgent MXBean", e);
        }
    }

    @Override
    public void run() {
        runner = new Thread() {
            @Override
            public void run() {
            boolean cycleFailed = false;
            for (; ; ) {
                try {
                    if (stopped || !processCommands())
                        break;
                    updateReload();
                    registerManagementIfReady();
                    cycleFailed = false;
                } catch (Throwable t) {
                    LOGGER.log(cycleFailed ? AgentLogger.Level.DEBUG : AgentLogger.Level.ERROR,
                            "Error processing the scheduled commands, the scheduler continues", t);
                    cycleFailed = true;
                }

                // wait for 100 ms
                try {
                    sleep(100);
                } catch (InterruptedException e) {
                    break;
                }
            }
            }
        };

        runner.setDaemon(true);
        runner.start();
    }

    @Override
    public void stop() {
        stopped = true;
    }

    @Override
    public void onRedefinitionStepStarted() {
        redefinitionSteps.incrementAndGet();
        if (redefinitionReported) {
            redefinitionEndExpected = System.currentTimeMillis() + REDEFINITION_TIMEOUT;
        }
    }

    @Override
    public void onRedefinitionStepFinished() {
        redefinitionStepFinished = System.currentTimeMillis();
        redefinitionSteps.decrementAndGet();
    }

    @Override
    public void onRedefinitionRejected() {
        redefinitionEndExpected = 0;
    }

    @Override
    public void onClassesRedefined() {
        redefinitionReported = true;
        redefinitionEndExpected = 0;
        if (isOnClsRedefinedSupported) {
            synchronized (scheduledCommands) {
                for (ScheduleCommandConfig config : scheduledCommands.values()) {
                    config.classesRedefined = config.isOnClassRedefined;
                }
            }
        }
        processCommands();
    }

    private static class ScheduleCommandConfig {
        int timeout;

        // time when to run
        long time;

        // behaviour in case of conflict (running same command in progress)
        DuplicateSheduleBehaviour behaviour;

        // could be called after class redefinition
        boolean isOnClassRedefined;

        // the end of the redefinition was reported, the command does not wait for its time any more
        boolean classesRedefined;

        final long reloadId;

        private ScheduleCommandConfig(int timeout, DuplicateSheduleBehaviour behaviour, boolean isOnClassRedefined, long reloadId)
        {
            this.reloadId = reloadId;
            this.timeout = timeout;
            this.time = System.currentTimeMillis() + timeout;
            this.behaviour = behaviour;
            this.isOnClassRedefined = isOnClassRedefined;
        }

        public long getTime() {
            return time;
        }

        public DuplicateSheduleBehaviour getBehaviour() {
            return behaviour;
        }

        public boolean isOnClassRedefined() {
            return isOnClassRedefined;
        }
    }
}
