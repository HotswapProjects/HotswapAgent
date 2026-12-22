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

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Deque;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedList;
import java.util.List;
import java.util.ListIterator;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

import org.hotswap.agent.logging.AgentLogger;
import org.hotswap.agent.logging.AgentLoggerHandler;
import org.hotswap.agent.reload.ReloadReport.ClassReport;
import org.hotswap.agent.reload.ReloadReport.ClassReport.Source;
import org.hotswap.agent.reload.ReloadReport.ClassReport.Status;
import org.hotswap.agent.reload.ReloadReport.Message;
import org.hotswap.agent.reload.ReloadReport.StaticFields;
import org.hotswap.agent.util.RedefinitionCounter;

/**
 * Keeps a {@link ReloadReport} of each reload, the last {@value #HISTORY} in memory.
 * <p>
 * A reload starts with the first class redefined, whoever redefines it: HotswapAgent or someone else, e.g. a debugger.
 * The scheduler finishes it when no redefinition runs and no command scheduled during the reload is pending, see
 * {@link #update(int, boolean, Supplier)}. Nothing is recorded outside of a reload.
 */
public class ReloadTracker implements AgentLogger.Listener {

    static final int HISTORY = 20;

    static final int MAX_MESSAGES = 200;

    // the end of a redefinition by someone else is not reported, a class whose redefinition count did not move after
    // this time is taken as rejected. The JVM still links the new classes after the last transform, the reload of many
    // classes takes a while. A redefined class finishes the wait as soon as its count moves.
    static final long EXTERNAL_REDEFINITION_TIMEOUT = 5000;

    // a reload still waiting for commands after this time is finished anyway, as TIMED_OUT
    static final long MAX_DURATION = 60000;

    private final Object lock = new Object();

    // guarded by lock, written also under it
    private volatile Reload current;

    // guarded by lock, the oldest first
    private final LinkedList<ReloadReport> finished = new LinkedList<>();

    // guarded by lock
    private long lastId;

    // Incremented under lock, read by the scheduler before it checks the queue.
    private volatile int changes;

    // Each nested hotswap must report to the reload it started in, even after a timeout.
    private final ThreadLocal<Deque<Reload>> agentReloads = new ThreadLocal<>();

    private final long maxDuration;

    public ReloadTracker() {
        this(MAX_DURATION);
    }

    ReloadTracker(long maxDuration) {
        this.maxDuration = maxDuration;
    }

    /** @return the latest reload ID, including a reload in progress, or zero before the first reload */
    public long getLastStartedReloadId() {
        synchronized (lock) {
            return lastId;
        }
    }

    /**
     * @return true if a reload is in progress
     */
    public boolean isReloading() {
        return current != null;
    }

    /**
     * @return the id of the active reload, or zero when idle
     */
    public long getCurrentId() {
        Reload reload = current;
        return reload == null ? 0 : reload.id;
    }

    /**
     * The JVM passes a class being redefined to the transformer.
     */
    public void redefining(ClassLoader classLoader, Class<?> clazz) {
        int redefinitions = RedefinitionCounter.get(clazz);
        long now = now();
        synchronized (lock) {
            Deque<Reload> stack = agentReloads.get();
            Reload agent = stack == null ? null : stack.peek();
            if (agent != null && agent != current) {
                // Already timed out. The agent will supply the classes and their result when it returns.
                return;
            }
            Reload reload = open(now);
            Entry entry = reload.entry(classLoader, clazz);
            entry.redefinitions = redefinitions;
            entry.source = agent == null ? Source.EXTERNAL : Source.AGENT;
            entry.status = Status.UNKNOWN;
            entry.error = null;
            reload.lastRedefinition = now;
            changes++;
        }
    }

    /**
     * HotswapAgent is about to redefine classes. A reload starts even if the JVM rejects them before transformation.
     * The same thread must call {@link #agentRedefinitionFinished} in a finally block.
     */
    public void agentRedefinitionStarted() {
        synchronized (lock) {
            Deque<Reload> stack = agentReloads.get();
            if (stack == null) {
                stack = new ArrayDeque<>(1);
                agentReloads.set(stack);
            }
            stack.push(open(now()));
            changes++;
        }
    }

    /**
     * HotswapAgent redefined the classes, or the JVM rejected them. If the reload timed out, replace its snapshot
     * in the history, keeping its id, timeout and end time. Reports already returned to callers stay immutable.
     *
     * @param error null if the classes were redefined
     */
    public void agentRedefinitionFinished(Collection<Class<?>> classes, Throwable error) {
        Deque<Reload> stack = agentReloads.get();
        if (stack == null) {
            return;
        }
        Reload reload = stack.pop();
        if (stack.isEmpty()) {
            agentReloads.remove();
        }
        String failure = error == null ? null : error.toString();
        synchronized (lock) {
            for (Class<?> clazz : classes) {
                Entry entry = reload.entry(clazz.getClassLoader(), clazz);
                entry.source = Source.AGENT;
                entry.status = error == null ? Status.REDEFINED : Status.REJECTED;
                entry.error = failure;
            }
            if (reload == current) {
                reload.lastRedefinition = now();
                changes++;
            } else {
                for (ListIterator<ReloadReport> it = finished.listIterator(); it.hasNext(); ) {
                    ReloadReport report = it.next();
                    if (report.getId() == reload.id) {
                        it.set(reload.report(report.getEndTime(), true));
                        break;
                    }
                }
            }
        }
    }

    /**
     * Register a command atomically with respect to finishing the reload.
     *
     * @return the id of the reload waiting for this command, or zero if none
     */
    public long commandScheduled() {
        synchronized (lock) {
            if (current == null) {
                return 0;
            }
            changes++;
            return current.id;
        }
    }

    /**
     * @return a number which changes with each redefinition and each command scheduled during a reload, read by the
     * scheduler before it checks whether it is idle
     */
    public int getChangeCount() {
        return changes;
    }

    /**
     * ClassInitPlugin reports what it did with the static fields of a class.
     *
     * @param mode the value of classInit.staticFields applied
     */
    public void staticFields(ClassLoader classLoader, String className, String mode, Collection<String> reinitialized,
                             Collection<String> notReinitialized, Collection<String> initializedFromPreviousValues) {
        StaticFields staticFields = new StaticFields(mode, new ArrayList<>(reinitialized),
                new ArrayList<>(notReinitialized), new ArrayList<>(initializedFromPreviousValues));
        synchronized (lock) {
            Reload reload = current;
            if (reload != null) {
                Entry entry = reload.entries.get(new Key(classLoader, className));
                if (entry != null) {
                    entry.staticFields = staticFields;
                }
            }
        }
    }

    @Override
    public void logged(Class<?> clazz, AgentLogger.Level level, String message, Throwable throwable, Object... args) {
        Reload reload = current;
        if (reload == null || (level != AgentLogger.Level.ERROR && level != AgentLogger.Level.WARNING
                && level != AgentLogger.Level.RELOAD)) {
            return;
        }
        Message entry = new Message(now(), level.name(), clazz.getName(), AgentLoggerHandler.formatMessage(message, args),
                throwable != null ? throwable.toString() : null);
        synchronized (lock) {
            if (current == reload) {
                reload.add(entry, false);
            }
        }
    }

    /**
     * Called by the scheduler periodically during a reload.
     *
     * @param changeCount {@link #getChangeCount()} read before the scheduler checked whether it is idle, the reload
     *                    does not finish if something happened since
     * @param idle        no redefinition runs and no command scheduled during the reload is pending
     * @param waitingFor  what the scheduler waits for, logged if the reload takes too long
     * @return true if the reload finished
     */
    public boolean update(int changeCount, boolean idle, Supplier<String> waitingFor) {
        Reload reload = current;
        if (reload == null) {
            return true;
        }
        long now = now();
        boolean overdue = now - reload.startTime > maxDuration;
        if (!idle && !overdue) {
            return false;
        }
        // Formatting a command can run application code. Keep it outside the tracker lock.
        String note = overdue && !idle ? "Reload not finished after " + maxDuration + " ms, waiting for " + waitingFor.get() : null;
        synchronized (lock) {
            if (current != reload) {
                return true;
            }
            if (changes != changeCount && !overdue) {
                // redefined again or a command scheduled meanwhile
                return false;
            }
            // The transformer already read the counter on this Class. Never call an application class loader
            // from the scheduler, even when checking whether a debugger redefinition succeeded.
            boolean waitForJvm = !overdue && now - reload.lastRedefinition <= EXTERNAL_REDEFINITION_TIMEOUT;
            for (Entry entry : reload.entries.values()) {
                // The JVM may also transform loaded subclasses absent from the agent request.
                if (entry.source == Source.AGENT && entry.status == Status.UNKNOWN
                        && entry.redefinitions != RedefinitionCounter.UNKNOWN
                        && RedefinitionCounter.get(entry.clazz) > entry.redefinitions) {
                    entry.status = Status.REDEFINED;
                }
                if (entry.source == Source.EXTERNAL && entry.redefinitions != RedefinitionCounter.UNKNOWN) {
                    int count = RedefinitionCounter.get(entry.clazz);
                    if (count <= entry.redefinitions && waitForJvm) {
                        return false;
                    }
                    entry.status = count == RedefinitionCounter.UNKNOWN ? Status.UNKNOWN
                            : count > entry.redefinitions ? Status.REDEFINED : Status.REJECTED;
                }
            }
            if (note != null) {
                reload.add(new Message(now, AgentLogger.Level.WARNING.name(), ReloadTracker.class.getName(), note, null), true);
            }
            ReloadReport report = reload.report(now, note != null);
            finished.add(report);
            if (finished.size() > HISTORY) {
                finished.removeFirst();
            }
            current = null;
            lock.notifyAll();
        }
        return true;
    }

    /**
     * @return the reload in progress or null, the classes without a known outcome are UNKNOWN
     */
    public ReloadReport getCurrent() {
        synchronized (lock) {
            return current != null ? current.report(0, false) : null;
        }
    }

    /**
     * @return the last finished reload or null
     */
    public ReloadReport getLast() {
        synchronized (lock) {
            return finished.isEmpty() ? null : finished.getLast();
        }
    }

    /**
     * @return the finished reloads kept in memory whose id is greater than sinceId, the oldest first
     */
    public List<ReloadReport> getReloads(long sinceId) {
        List<ReloadReport> reloads = new ArrayList<>();
        synchronized (lock) {
            for (ReloadReport report : finished) {
                if (report.getId() > sinceId) {
                    reloads.add(report);
                }
            }
        }
        return reloads;
    }

    /**
     * Wait until a reload whose id is greater than sinceId has finished.
     * A late agent result can update a timed-out report in the history without advancing its id.
     * Read {@link #getReloads(long)} again to see it. Plugin results after the timeout are excluded.
     *
     * @return the oldest such reload kept in memory or null after the timeout
     */
    public ReloadReport waitForReload(long sinceId, long timeoutMillis) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMillis);
        synchronized (lock) {
            for (;;) {
                for (ReloadReport report : finished) {
                    if (report.getId() > sinceId) {
                        return report;
                    }
                }
                long remaining = TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime());
                if (remaining <= 0) {
                    return null;
                }
                lock.wait(remaining);
            }
        }
    }

    long now() {
        return System.currentTimeMillis();
    }

    // under the lock
    private Reload open(long now) {
        if (current == null) {
            current = new Reload(++lastId, now);
        }
        return current;
    }

    private static class Reload {
        final long id;
        final long startTime;
        long lastRedefinition;
        final Map<Key, Entry> entries = new LinkedHashMap<>();
        final List<Message> messages = new ArrayList<>();
        int droppedMessages;
        boolean errorLogged;

        Reload(long id, long startTime) {
            this.id = id;
            this.startTime = startTime;
            this.lastRedefinition = startTime;
        }

        Entry entry(ClassLoader classLoader, Class<?> clazz) {
            Key key = new Key(classLoader, clazz.getName());
            Entry entry = entries.get(key);
            if (entry == null) {
                entry = new Entry(classLoader, clazz);
                entries.put(key, entry);
            }
            return entry;
        }

        /**
         * Errors displace lower priority messages. Only the timeout reason may displace an error.
         */
        void add(Message message, boolean timeoutReason) {
            boolean error = AgentLogger.Level.ERROR.name().equals(message.getLevel());
            errorLogged |= error;
            if (messages.size() >= MAX_MESSAGES) {
                droppedMessages++;
                if (!error && !timeoutReason) {
                    return;
                }
                if (!removeOldest(AgentLogger.Level.RELOAD) && !removeOldest(AgentLogger.Level.WARNING)) {
                    if (!timeoutReason) {
                        return;
                    }
                    messages.remove(0);
                }
            }
            messages.add(message);
        }

        private boolean removeOldest(AgentLogger.Level level) {
            for (Iterator<Message> it = messages.iterator(); it.hasNext(); ) {
                if (it.next().getLevel().equals(level.name())) {
                    it.remove();
                    return true;
                }
            }
            return false;
        }

        /**
         * @param endTime  0 while in progress
         * @param timedOut something was still running at the end
         */
        ReloadReport report(long endTime, boolean timedOut) {
            List<ClassReport> classes = new ArrayList<>();
            boolean errors = errorLogged;
            for (Entry entry : entries.values()) {
                Status status = endTime == 0 && entry.source == Source.EXTERNAL ? Status.UNKNOWN : entry.status;
                errors |= status == Status.REJECTED;
                classes.add(new ClassReport(entry.className, entry.classLoaderName, entry.source, status, entry.error,
                        entry.staticFields));
            }
            ReloadReport.State state = endTime == 0 ? ReloadReport.State.IN_PROGRESS
                    : timedOut ? ReloadReport.State.TIMED_OUT
                    : errors ? ReloadReport.State.FINISHED_WITH_ERRORS : ReloadReport.State.FINISHED;
            return new ReloadReport(id, startTime, endTime, state, classes, messages, droppedMessages);
        }
    }

    private static class Entry {
        final Class<?> clazz;
        final String className;
        final String classLoaderName;
        Source source = Source.EXTERNAL;
        // the count when the JVM transformed the class the last time
        int redefinitions = RedefinitionCounter.UNKNOWN;
        Status status = Status.UNKNOWN;
        String error;
        StaticFields staticFields;

        Entry(ClassLoader classLoader, Class<?> clazz) {
            this.clazz = clazz;
            this.className = clazz.getName();
            this.classLoaderName = ReloadReport.loaderName(classLoader);
        }
    }

    private static class Key {
        final ClassLoader classLoader;
        final String className;

        Key(ClassLoader classLoader, String className) {
            this.classLoader = classLoader;
            this.className = className;
        }

        @Override
        public boolean equals(Object o) {
            if (!(o instanceof Key)) {
                return false;
            }
            Key key = (Key) o;
            return classLoader == key.classLoader && className.equals(key.className);
        }

        @Override
        public int hashCode() {
            return 31 * System.identityHashCode(classLoader) + className.hashCode();
        }
    }
}
