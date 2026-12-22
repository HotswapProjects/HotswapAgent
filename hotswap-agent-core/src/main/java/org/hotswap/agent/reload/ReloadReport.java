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

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * Outcome of one reload: the classes redefined and rejected, the static fields ClassInitPlugin left with old values and
 * the messages logged meanwhile. Immutable, taken by {@link ReloadTracker}.
 */
public class ReloadReport {

    /** Stable key shared by reports and the per-loader management attributes. */
    public static String loaderName(ClassLoader loader) {
        return loader == null ? "bootstrap"
                : loader.getClass().getName() + "@" + Integer.toHexString(System.identityHashCode(loader));
    }

    public enum State {
        IN_PROGRESS,
        FINISHED,
        // a class was rejected or an error was logged
        FINISHED_WITH_ERRORS,
        // a redefinition or a command was still running after the time limit, the report is not complete. The messages
        // and the classes tell about the errors until then.
        TIMED_OUT
    }

    private final long id;
    private final long startTime;
    private final long endTime;
    private final State state;
    private final List<ClassReport> classes;
    private final List<Message> messages;
    private final int droppedMessages;

    ReloadReport(long id, long startTime, long endTime, State state, List<ClassReport> classes, List<Message> messages,
                 int droppedMessages) {
        this.id = id;
        this.startTime = startTime;
        this.endTime = endTime;
        this.state = state;
        this.classes = Collections.unmodifiableList(new ArrayList<>(classes));
        this.messages = Collections.unmodifiableList(new ArrayList<>(messages));
        this.droppedMessages = droppedMessages;
    }

    /**
     * @return number of the reload, counted from 1
     */
    public long getId() {
        return id;
    }

    /**
     * @return when the first class was redefined, in milliseconds since the epoch
     */
    public long getStartTime() {
        return startTime;
    }

    /**
     * @return when the reload finished, in milliseconds since the epoch, 0 while it is in progress
     */
    public long getEndTime() {
        return endTime;
    }

    public State getState() {
        return state;
    }

    /**
     * @return the classes in the order of their first redefinition
     */
    public List<ClassReport> getClasses() {
        return classes;
    }

    /**
     * @return messages logged at RELOAD, WARNING and ERROR level during the reload
     */
    public List<Message> getMessages() {
        return messages;
    }

    /**
     * @return number of messages left out because there were too many
     */
    public int getDroppedMessages() {
        return droppedMessages;
    }

    @Override
    public String toString() {
        StringBuilder text = new StringBuilder("Reload ").append(id).append(' ').append(state);
        if (endTime != 0) {
            text.append(" in ").append(endTime - startTime).append(" ms");
        }
        text.append(": ").append(classes);
        if (!messages.isEmpty()) {
            text.append(", messages: ").append(messages);
        }
        return text.toString();
    }

    /**
     * A redefined class.
     */
    public static class ClassReport {

        public enum Source {
            // HotswapAgent redefined it, autoHotswap or a plugin
            AGENT,
            // someone else redefined it, e.g. a debugger
            EXTERNAL
        }

        public enum Status {
            REDEFINED,
            REJECTED,
            // the JVM does not tell, or the reload is in progress
            UNKNOWN
        }

        private final String className;
        private final String classLoader;
        private final Source source;
        private final Status status;
        private final String error;
        private final StaticFields staticFields;

        ClassReport(String className, String classLoader, Source source, Status status, String error, StaticFields staticFields) {
            this.className = className;
            this.classLoader = classLoader;
            this.source = source;
            this.status = status;
            this.error = error;
            this.staticFields = staticFields;
        }

        public String getClassName() {
            return className;
        }

        /**
         * @return class name and identity hash code of the class loader
         */
        public String getClassLoader() {
            return classLoader;
        }

        /**
         * @return who redefined the class the last time in this reload
         */
        public Source getSource() {
            return source;
        }

        /**
         * @return outcome of the last redefinition of the class in this reload
         */
        public Status getStatus() {
            return status;
        }

        /**
         * @return the error of the JVM if HotswapAgent redefined the class and the JVM rejected it, otherwise null
         */
        public String getError() {
            return error;
        }

        /**
         * @return what ClassInitPlugin did with the static fields, null if it reported nothing
         */
        public StaticFields getStaticFields() {
            return staticFields;
        }

        @Override
        public String toString() {
            StringBuilder text = new StringBuilder(className).append(' ').append(status).append(" (").append(source).append(')');
            if (error != null) {
                text.append(' ').append(error);
            }
            if (staticFields != null) {
                text.append(' ').append(staticFields);
            }
            return text.toString();
        }
    }

    /**
     * What ClassInitPlugin did with the static fields during a reload.
     */
    public static class StaticFields {
        private final String mode;
        private final List<String> reinitialized;
        private final List<String> notReinitialized;
        private final List<String> initializedFromPreviousValues;

        StaticFields(String mode, List<String> reinitialized, List<String> notReinitialized, List<String> initializedFromPreviousValues) {
            this.mode = mode;
            this.reinitialized = Collections.unmodifiableList(new ArrayList<>(reinitialized));
            this.notReinitialized = Collections.unmodifiableList(new ArrayList<>(notReinitialized));
            this.initializedFromPreviousValues = Collections.unmodifiableList(new ArrayList<>(initializedFromPreviousValues));
        }

        /**
         * @return the value of classInit.staticFields applied: new, changed or all
         */
        public String getMode() {
            return mode;
        }

        /**
         * @return fields set again by the new initializer
         */
        public List<String> getReinitialized() {
            return reinitialized;
        }

        /**
         * @return fields whose initializer changed and which keep their old values
         */
        public List<String> getNotReinitialized() {
            return notReinitialized;
        }

        /**
         * @return existing fields whose value was computed from the previous values of the reinitialized ones
         */
        public List<String> getInitializedFromPreviousValues() {
            return initializedFromPreviousValues;
        }

        @Override
        public String toString() {
            return "staticFields=" + mode + " reinitialized=" + reinitialized + " notReinitialized=" + notReinitialized
                    + " initializedFromPreviousValues=" + initializedFromPreviousValues;
        }
    }

    /**
     * A message logged during the reload.
     */
    public static class Message {
        private final long time;
        private final String level;
        private final String logger;
        private final String text;
        private final String throwable;

        Message(long time, String level, String logger, String text, String throwable) {
            this.time = time;
            this.level = level;
            this.logger = logger;
            this.text = text;
            this.throwable = throwable;
        }

        public long getTime() {
            return time;
        }

        /**
         * @return RELOAD, WARNING or ERROR
         */
        public String getLevel() {
            return level;
        }

        /**
         * @return name of the class which logged the message
         */
        public String getLogger() {
            return logger;
        }

        public String getText() {
            return text;
        }

        /**
         * @return the logged exception, null if there is none
         */
        public String getThrowable() {
            return throwable;
        }

        @Override
        public String toString() {
            return level + " " + logger + ": " + text + (throwable != null ? " " + throwable : "");
        }
    }
}
