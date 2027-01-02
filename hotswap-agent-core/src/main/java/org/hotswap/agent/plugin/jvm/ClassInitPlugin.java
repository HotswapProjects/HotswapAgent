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
package org.hotswap.agent.plugin.jvm;

import java.io.IOException;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

import org.hotswap.agent.annotation.LoadEvent;
import org.hotswap.agent.annotation.OnClassLoadEvent;
import org.hotswap.agent.annotation.Plugin;
import org.hotswap.agent.command.Command;
import org.hotswap.agent.config.PluginManager;
import org.hotswap.agent.javassist.CannotCompileException;
import org.hotswap.agent.javassist.CtClass;
import org.hotswap.agent.javassist.CtConstructor;
import org.hotswap.agent.javassist.CtField;
import org.hotswap.agent.javassist.CtMethod;
import org.hotswap.agent.javassist.Modifier;
import org.hotswap.agent.javassist.NotFoundException;
import org.hotswap.agent.javassist.bytecode.BadBytecode;
import org.hotswap.agent.javassist.expr.ExprEditor;
import org.hotswap.agent.javassist.expr.FieldAccess;
import org.hotswap.agent.logging.AgentLogger;
import org.hotswap.agent.util.RedefinitionCounter;
import org.hotswap.agent.util.clinit.StaticInitializer;
import org.hotswap.agent.util.clinit.StaticInitializer.Difference;
import org.hotswap.agent.util.clinit.StaticInitializer.Statement;
import org.hotswap.agent.util.clinit.StaticInitializerRegistry;
import org.hotswap.agent.util.clinit.StaticInitializerRegistry.Change;

/**
 * ClassInitPlugin initializes static (class) variables after class redefinition. Initializes new enumeration values.
 *
 * @author Vladimir Dvorak
 */
@Plugin(name = "ClassInitPlugin",
        description = "Initialize empty static fields (left by DCEVM) using code from <clinit> method.",
        testedVersions = {"DCEVM"})
public class ClassInitPlugin {

    private static AgentLogger LOGGER = AgentLogger.getLogger(ClassInitPlugin.class);

    private static final String HOTSWAP_AGENT_CLINIT_METHOD = "$$ha$clinit";

    private static final String STATIC_FIELDS_PROPERTY = "classInit.staticFields";

    /**
     * Which static fields are initialized after redefinition, in addition to what follows from a changed enum.
     * Ordered from weakest to strongest for overlapping redefinitions.
     */
    private enum StaticFields {
        // added fields
        NEW,
        // added fields and fields with a changed initializer
        CHANGED,
        // all fields
        ALL
    }

    // Commands which are going to run $$ha$clinit, from the oldest one. A later redefinition replaces the method before
    // a queued command can invoke it, so only the last redefinition accepted by the JVM runs it, for the older ones too.
    private static final Map<Class<?>, List<InitCommand>> PENDING = new HashMap<>();

    public static boolean reloadFlag;

    @OnClassLoadEvent(classNameRegexp = ".*", events = LoadEvent.REDEFINE)
    public static void patch(final CtClass ctClass, final ClassLoader classLoader, final Class<?> originalClass) throws IOException, CannotCompileException, NotFoundException {
        try {
            doPatch(ctClass, classLoader, originalClass);
        } finally {
            updateReloadFlag(0);
        }
    }

    // commands scheduled and not finished
    private static int scheduledCommands;

    private static synchronized void updateReloadFlag(int scheduled) {
        scheduledCommands += scheduled;
        reloadFlag = scheduledCommands > 0;
    }

    private static void doPatch(final CtClass ctClass, final ClassLoader classLoader, final Class<?> originalClass) throws CannotCompileException {

        if (isSyntheticClass(originalClass)) {
            return;
        }

        settlePending(originalClass);

        final String className = ctClass.getName();

        try {
            CtMethod origMethod = ctClass.getDeclaredMethod(HOTSWAP_AGENT_CLINIT_METHOD);
            ctClass.removeMethod(origMethod);
        } catch (org.hotswap.agent.javassist.NotFoundException ex) {
            // swallow
        }

        final boolean enumReordered = isEnumReordered(ctClass, originalClass);
        if (enumReordered) {
            LOGGER.debug("Enum order changed for {} -> will reinitialize enum constant fields.", className);
        }

        StaticInitializerRegistry registry = PluginManager.getInstance().getHotswapTransformer().getStaticInitializers();
        final Change change = registry.getLastChange(originalClass);
        final boolean changed = change != null && change.isChanged();
        Difference difference = changed && change.getBefore() != null && change.getAfter() != null
                ? compare(change, ctClass, originalClass, enumReordered) : null;

        final StaticFields mode = effectiveMode(originalClass, staticFields(classLoader, className));
        CtConstructor clinit = ctClass.getClassInitializer();

        if (clinit == null) {
            Report report = report(className, mode, difference, Collections.<String>emptySet(),
                    Collections.<String>emptySet());
            if (changed) {
                schedule(new InitCommand(classLoader, originalClass, StaticFields.NEW, false, change, report));
            }
            return;
        }

        LOGGER.debug("Adding " + HOTSWAP_AGENT_CLINIT_METHOD + " to class: {}", className);
        CtConstructor haClinit = new CtConstructor(clinit, ctClass, null);
        haClinit.getMethodInfo().setName(HOTSWAP_AGENT_CLINIT_METHOD);
        haClinit.setModifiers(Modifier.PUBLIC | Modifier.STATIC);
        ctClass.addConstructor(haClinit);

        final boolean all = mode == StaticFields.ALL;
        // all runs also the code which writes no field
        final boolean reinitializeStatics[] = new boolean[] { all };
        final Set<String> reinitialized = new TreeSet<>();
        // a write to a field of another class is taken for an added field, which is kept where nothing new is asked for
        final boolean foreignFields = mode == StaticFields.NEW
                || mode == StaticFields.CHANGED && changed && difference == null;
        // null if not understood
        final StaticInitializer code = mode != StaticFields.NEW ? parse(ctClass, haClinit) : null;
        if (mode == StaticFields.CHANGED && difference != null && code != null) {
            for (String field : difference.getChanged()) {
                // the code may be changed by a plugin
                if (!code.isEnumField(field) && code.isInitializerOf(field)) {
                    reinitialized.add(field);
                }
            }
            removeUnchanged(code, ctClass, originalClass, haClinit, reinitialized, enumReordered);
        } else if (all && code != null && originalClass.isEnum()) {
            removeKeptEnumConstants(code, ctClass, originalClass, haClinit, enumReordered);
        }

        haClinit.instrument(
            new ExprEditor() {
                public void edit(FieldAccess f) throws CannotCompileException {
                    try {
                        if (f.isStatic() && f.isWriter() && (foreignFields || f.getClassName().equals(className))) {
                            Field originalField = null;
                            try {
                                originalField = originalClass.getDeclaredField(f.getFieldName());
                            } catch (NoSuchFieldException e) {
                                LOGGER.debug("New field will be initialized {}", f.getFieldName());
                                reinitializeStatics[0] = true;
                            }
                            if (originalField != null && (reinitialized.contains(f.getFieldName())
                                    || all && (code == null || !code.isEnumField(f.getFieldName())))) {
                                LOGGER.debug("Old field will be initialized {}", f.getFieldName());
                                reinitialized.add(f.getFieldName());
                                reinitializeStatics[0] = true;
                            } else if (originalField != null) {
                                // Enum class contains an array field, in javac it's name starts with $VALUES,
                                // in eclipse compiler starts with ENUM$VALUES
                                if (originalClass.isEnum() && f.getSignature().startsWith("[L")
                                        && (f.getFieldName().startsWith("$VALUES")
                                            || f.getFieldName().startsWith("ENUM$VALUES"))) {
                                    if (reinitializeStatics[0]) {
                                        LOGGER.debug("New field will be initialized {}", f.getFieldName());
                                    } else {
                                        if (enumReordered) {
                                            reinitializeStatics[0] = true;
                                        } else {
                                            reinitializeStatics[0] = checkOldEnumValues(ctClass, originalClass);
                                        }
                                    }
                                } else {
                                    if (!originalField.isEnumConstant() || !enumReordered) {
                                        LOGGER.debug("Skipping old field {}", f.getFieldName());
                                        f.replace("{}");
                                    }
                                }
                            }
                        }
                    } catch (Exception e) {
                        LOGGER.error("Patching " + HOTSWAP_AGENT_CLINIT_METHOD + " method failed.", e);
                    }
                }

            }
        );

        Report report = report(className, mode, difference, reinitialized,
                changed && code != null && !all ? staleFields(code, reinitialized, originalClass) : Collections.<String>emptySet());

        if (reinitializeStatics[0] || changed) {
            schedule(new InitCommand(classLoader, originalClass, mode, reinitializeStatics[0], change, report));
        }
    }

    /**
     * The previous redefinitions of the class are finished when a new one starts. Remember which of them the JVM accepted
     * before the new one moves the counter, a rejected one would be taken for accepted then.
     */
    private static void settlePending(Class<?> clazz) {
        synchronized (PENDING) {
            for (InitCommand pending : PENDING.getOrDefault(clazz, Collections.<InitCommand>emptyList())) {
                if (pending.accepted == null) {
                    pending.accepted = pending.isAccepted();
                }
            }
        }
    }

    private static StaticFields effectiveMode(Class<?> clazz, StaticFields requested) {
        StaticFields mode = requested;
        synchronized (PENDING) {
            for (InitCommand pending : PENDING.getOrDefault(clazz, Collections.<InitCommand>emptyList())) {
                // A rejected redefinition also scheduled a command, but did not install its initializer.
                if (pending.mode.compareTo(mode) > 0 && !Boolean.FALSE.equals(pending.isAccepted())) {
                    mode = pending.mode;
                }
            }
        }
        return mode;
    }

    private static void schedule(InitCommand command) {
        if (command.initialize) {
            synchronized (PENDING) {
                PENDING.computeIfAbsent(command.originalClass, k -> new ArrayList<>()).add(command);
            }
        }
        updateReloadFlag(1);
        try {
            // Proxy redefinition has a delay of 100 ms and must finish before initialization.
            PluginManager.getInstance().getScheduler().scheduleCommandOnClassesRedefinedOrTimeout(command, 150);
        } catch (RuntimeException | Error e) {
            command.finished();
            throw e;
        }
    }

    /**
     * Runs when the class should be redefined already.
     */
    private static class InitCommand implements Command {
        private final ClassLoader classLoader;
        private final String className;
        private final int redefinitions;
        private final StaticFields mode;
        private final boolean initialize;
        private final Class<?> originalClass;
        // null if the class is not recorded
        private final Change change;
        private final Report report;
        // set when the next redefinition of the class starts, null if not known
        private volatile Boolean accepted;

        InitCommand(ClassLoader classLoader, Class<?> originalClass, StaticFields mode, boolean initialize, Change change, Report report) {
            this.classLoader = classLoader;
            this.className = originalClass.getName();
            this.redefinitions = RedefinitionCounter.get(originalClass);
            this.mode = mode;
            this.initialize = initialize;
            this.change = change;
            this.report = report;
            this.originalClass = originalClass;
        }

        @Override
        public void executeCommand() {
            try {
                Class<?> clazz = originalClass;
                // null if not known
                Boolean redefined = isRedefined();
                if (Boolean.FALSE.equals(redefined)) {
                    LOGGER.debug("Class {} was not redefined, its static fields are not initialized", className);
                    return;
                }
                StaticInitializerRegistry registry = PluginManager.getInstance().getHotswapTransformer().getStaticInitializers();
                Change lastChange = registry.getLastChange(classLoader, className);
                boolean last = change == null || lastChange == change;
                if (!last && lastChange != null && !isRedefinedAgain(clazz, lastChange)) {
                    // the later redefinition was rejected, nothing does what follows from this one but this command
                    last = registry.rejectedAfter(classLoader, className, change, lastChange);
                }
                if (!last && mode != StaticFields.NEW) {
                    // the record was not updated, so the last redefinition does what follows from this one as well
                    LOGGER.debug("Class {} was redefined again, its static fields are initialized then", className);
                    return;
                }
                if (initialize && !claimInitializer()) {
                    LOGGER.debug("Initializer of class {} is invoked by a later redefinition", className);
                    return;
                }
                if (initialize) {
                    Method m = clazz.getDeclaredMethod(HOTSWAP_AGENT_CLINIT_METHOD, new Class[] {});
                    m.setAccessible(true);
                    m.invoke(null, new Object[] {});
                    LOGGER.debug("Initializer {} invoked for class {}", HOTSWAP_AGENT_CLINIT_METHOD, className);
                }
                if (change == null || !last) {
                    return;
                }
                if (redefined == null) {
                    registry.discard(classLoader, className, change);
                } else {
                    registry.applied(classLoader, className, change);
                    if (report != null) {
                        // In "all" mode an unchanged initializer runs too. Report its effects without logging a change.
                        if (change.isChanged()) {
                            LOGGER.reload(report.toString());
                        }
                        PluginManager.getInstance().getReloadTracker().staticFields(classLoader, className,
                                report.mode.name().toLowerCase(Locale.ENGLISH), report.reinitialized, report.notReinitialized,
                                report.stale);
                    }
                }
            } catch (Exception e) {
                LOGGER.error("Error initializing redefined class {}", e, className);
            } finally {
                finished();
            }
        }

        private void finished() {
            synchronized (PENDING) {
                List<InitCommand> commands = PENDING.get(originalClass);
                if (commands != null && commands.remove(this) && commands.isEmpty()) {
                    PENDING.remove(originalClass);
                }
            }
            updateReloadFlag(-1);
        }

        /**
         * Commands of one class may run at the same time and in any order.
         *
         * @return false if the command of a later redefinition invokes the initializer, or has invoked it already
         */
        private boolean claimInitializer() {
            synchronized (PENDING) {
                List<InitCommand> commands = PENDING.get(originalClass);
                int index = commands != null ? commands.indexOf(this) : -1;
                if (index < 0) {
                    return false;
                }
                for (InitCommand later : commands.subList(index + 1, commands.size())) {
                    if (!Boolean.FALSE.equals(later.isAccepted())) {
                        return false;
                    }
                }
                commands.subList(0, index).clear();
                return true;
            }
        }

        /**
         * @return whether the JVM accepted the redefinition so far, null if not known. Does not wait.
         */
        private Boolean isAccepted() {
            Boolean result = change != null ? change.getResult() : null;
            if (result == null) {
                result = accepted;
            }
            if (result != null) {
                return result;
            }
            // valid until the next redefinition moves the counter
            int current = RedefinitionCounter.get(originalClass);
            return current != RedefinitionCounter.UNKNOWN && redefinitions != RedefinitionCounter.UNKNOWN
                    ? (Boolean) (current > redefinitions) : null;
        }

        private Boolean isRedefined() {
            Boolean accepted = isAccepted();
            return accepted == null && change != null ? change.waitForResult() : accepted;
        }

        /**
         * @param lastChange the change of a later redefinition
         * @return false if the later redefinition is known to be rejected
         */
        private boolean isRedefinedAgain(Class<?> clazz, Change lastChange) {
            int current = RedefinitionCounter.get(clazz);
            if (current != RedefinitionCounter.UNKNOWN && redefinitions != RedefinitionCounter.UNKNOWN) {
                // the counter moved by this redefinition only
                return current > redefinitions + 1;
            }
            // not known for a redefinition by someone else, e.g. a debugger
            return !Boolean.FALSE.equals(lastChange.waitForResult());
        }
    }

    private static Difference compare(Change change, CtClass ctClass, Class<?> originalClass, boolean enumReordered) {
        Set<String> declared = new HashSet<>();
        Set<String> existing = new HashSet<>();
        for (CtField field : ctClass.getDeclaredFields()) {
            if (Modifier.isStatic(field.getModifiers())) {
                declared.add(field.getName());
                try {
                    originalClass.getDeclaredField(field.getName());
                    existing.add(field.getName());
                } catch (NoSuchFieldException e) {
                    // added
                }
            }
        }
        Difference difference = StaticInitializer.compare(change.getBefore(), change.getAfter(), existing, declared);
        if (enumReordered) {
            // the constants are created again
            difference.getRestart().removeAll(change.getAfter().getEnumConstants());
        }
        return difference;
    }

    private static StaticFields staticFields(ClassLoader classLoader, String className) {
        String value = PluginManager.getInstance().getStaticFieldPolicy(classLoader, className);
        if (value == null || value.trim().isEmpty()) {
            return StaticFields.NEW;
        }
        try {
            return StaticFields.valueOf(value.trim().toUpperCase(Locale.ENGLISH));
        } catch (IllegalArgumentException e) {
            LOGGER.warning("Unknown value '{}' of {}, using 'new'. Available values are new, changed, all.", value, STATIC_FIELDS_PROPERTY);
            return StaticFields.NEW;
        }
    }

    private static StaticInitializer parse(CtClass ctClass, CtConstructor haClinit) {
        try {
            return StaticInitializer.parse(ctClass.getClassFile2(), haClinit.getMethodInfo2());
        } catch (Exception e) {
            LOGGER.debug("Static initializer of {} is not understood.", e, ctClass.getName());
            return null;
        }
    }

    /**
     * Remove the code of unchanged fields, the whole expressions, and the side effects. Left is the code of the added and
     * the reinitialized fields, and code from which an added field cannot be separated.
     * <p>
     * When the constants of an enum change, the added ones and the code outside of the initializers of fields are left.
     */
    private static void removeUnchanged(StaticInitializer code, CtClass ctClass, Class<?> originalClass, CtConstructor haClinit,
                                        Set<String> reinitialized, boolean enumReordered) throws CannotCompileException {
        Map<Integer, Boolean> addedOnly = new HashMap<>();
        Set<Integer> writingAdded = new HashSet<>();
        for (Statement statement : code.getStatements()) {
            boolean touchesExisting = statement.isReachingClass();
            boolean touchesAdded = false;
            for (String field : statement.getWrittenFields()) {
                if (!isDeclared(originalClass, field)) {
                    writingAdded.add(statement.getGroup());
                }
            }
            Set<String> fields = new HashSet<>(statement.getReadFields());
            fields.addAll(statement.getWrittenFields());
            for (String field : fields) {
                if (isDeclared(originalClass, field)) {
                    touchesExisting = true;
                } else {
                    touchesAdded = true;
                }
            }
            // the statements of a group are considered together, one of them touching an added field is enough
            int group = statement.getGroup();
            if (touchesExisting) {
                addedOnly.put(group, false);
            } else if (touchesAdded) {
                addedOnly.putIfAbsent(group, true);
            }
        }
        boolean enumChanged = originalClass.isEnum() && isEnumChanged(ctClass, originalClass, enumReordered);
        Set<Statement> removed = keptEnumConstants(code, originalClass, enumChanged, enumReordered);
        for (Statement statement : code.getStatements()) {
            String field = statement.getField();
            boolean keep;
            if (field == null) {
                keep = enumChanged || writingAdded.contains(statement.getGroup())
                        || Boolean.TRUE.equals(addedOnly.get(statement.getGroup()));
            } else {
                keep = code.isEnumField(field) || reinitialized.contains(field) || !isDeclared(originalClass, field);
            }
            if (!keep) {
                removed.add(statement);
            }
        }
        remove(ctClass, haClinit, removed);
    }

    private static void removeKeptEnumConstants(StaticInitializer code, CtClass ctClass, Class<?> originalClass,
                                                CtConstructor haClinit, boolean enumReordered) throws CannotCompileException {
        boolean enumChanged = isEnumChanged(ctClass, originalClass, enumReordered);
        remove(ctClass, haClinit, keptEnumConstants(code, originalClass, enumChanged, enumReordered));
    }

    /**
     * @return the code creating the constants which are kept, so that their constructors do not run again, and creating
     * the array of the constants if it does not change
     */
    private static Set<Statement> keptEnumConstants(StaticInitializer code, Class<?> originalClass, boolean enumChanged,
                                                    boolean enumReordered) {
        Set<Statement> statements = new HashSet<>();
        if (!originalClass.isEnum()) {
            return statements;
        }
        // an argument of a constant may be evaluated by statements connected by local variables
        Map<Integer, Set<String>> written = new HashMap<>();
        for (Statement statement : code.getStatements()) {
            written.computeIfAbsent(statement.getGroup(), k -> new HashSet<>()).addAll(statement.getWrittenFields());
        }
        for (Statement statement : code.getStatements()) {
            boolean kept = !written.get(statement.getGroup()).isEmpty();
            for (String field : written.get(statement.getGroup())) {
                kept &= code.isEnumField(field) && (isEnumConstant(originalClass, field) ? !enumReordered
                        : !enumChanged && isDeclared(originalClass, field));
            }
            if (kept) {
                statements.add(statement);
            }
        }
        return statements;
    }

    private static void remove(CtClass ctClass, CtConstructor haClinit, Set<Statement> statements) throws CannotCompileException {
        try {
            StaticInitializer.remove(haClinit.getMethodInfo(), statements);
            haClinit.getMethodInfo().rebuildStackMapIf6(ctClass.getClassPool(), ctClass.getClassFile2());
        } catch (BadBytecode e) {
            throw new CannotCompileException(e);
        }
    }

    /**
     * @return true if enum constants were added, removed or reordered
     */
    private static boolean isEnumChanged(CtClass ctClass, Class<?> originalClass, boolean enumReordered) {
        Set<String> constants = new HashSet<>();
        for (CtField field : ctClass.getDeclaredFields()) {
            if ((field.getModifiers() & Modifier.ENUM) != 0) {
                constants.add(field.getName());
            }
        }
        Set<String> originalConstants = new HashSet<>();
        for (Object constant : originalClass.getEnumConstants()) {
            originalConstants.add(((Enum<?>) constant).name());
        }
        return enumReordered || !constants.equals(originalConstants);
    }

    private static boolean isEnumConstant(Class<?> clazz, String field) {
        try {
            return clazz.getDeclaredField(field).isEnumConstant();
        } catch (NoSuchFieldException e) {
            return false;
        }
    }

    /**
     * @return existing fields which were initialized from the previous values of the reinitialized ones
     */
    private static Set<String> staleFields(StaticInitializer code, Set<String> reinitialized, Class<?> originalClass) {
        Set<String> stale = new TreeSet<>();
        for (String field : code.getReaders(reinitialized)) {
            if (isDeclared(originalClass, field)) {
                stale.add(field);
            }
        }
        return stale;
    }

    private static boolean isDeclared(Class<?> clazz, String field) {
        try {
            clazz.getDeclaredField(field);
            return true;
        } catch (NoSuchFieldException e) {
            return false;
        }
    }

    /**
     * @return what to log and to put in the reload report, or null
     */
    private static Report report(String className, StaticFields mode, Difference difference, Set<String> reinitialized,
                                 Set<String> stale) {
        if (difference == null) {
            return reinitialized.isEmpty() ? null : new Report(className, mode, false, reinitialized,
                    Collections.<String>emptySet(), Collections.<String>emptySet());
        }
        if (difference.isEmpty() && reinitialized.isEmpty()) {
            return null;
        }
        Set<String> kept = new TreeSet<>(difference.getRestart());
        kept.addAll(difference.getChanged());
        kept.removeAll(reinitialized);
        return new Report(className, mode, true, reinitialized, kept, stale);
    }

    /**
     * What happened to the static fields during a reload.
     */
    private static class Report {
        private final String className;
        private final StaticFields mode;
        // false if the difference is not known
        private final boolean compared;
        private final Set<String> reinitialized;
        private final Set<String> notReinitialized;
        private final Set<String> stale;

        Report(String className, StaticFields mode, boolean compared, Set<String> reinitialized, Set<String> notReinitialized,
               Set<String> stale) {
            this.className = className;
            this.mode = mode;
            this.compared = compared;
            this.reinitialized = reinitialized;
            this.notReinitialized = notReinitialized;
            this.stale = stale;
        }

        /**
         * @return one line to log
         */
        @Override
        public String toString() {
            if (!compared) {
                return "Static initializer of class " + className + " redefined, fields reinitialized: " + reinitialized + ".";
            }
            StringBuilder report = new StringBuilder("Static initializer of class ").append(className).append(" changed");
            if (!reinitialized.isEmpty()) {
                report.append(", fields reinitialized: ").append(reinitialized);
            }
            if (!notReinitialized.isEmpty()) {
                report.append(", fields not reinitialized: ").append(notReinitialized);
            }
            if (!stale.isEmpty()) {
                report.append(", fields initialized from the previous values: ").append(stale);
            }
            if (reinitialized.isEmpty() && notReinitialized.isEmpty()) {
                report.append(" outside of the initializers of fields");
            }
            return report.append('.').toString();
        }
    }

    private static boolean checkOldEnumValues(CtClass ctClass, Class<?> originalClass) {
        if (ctClass.isEnum()) {
            // Check if some field from original enumeration was deleted
            Enum<?>[] enumConstants = (Enum<?>[]) originalClass.getEnumConstants();
            for (Enum<?> en : enumConstants) {
                try {
                    CtField existing = ctClass.getDeclaredField(en.toString());
                } catch (NotFoundException e) {
                    LOGGER.debug("Enum field deleted. $VALUES will be reinitialized {}", en.toString());
                    return true;
                }
            }
        } else {
            LOGGER.error("Patching " + HOTSWAP_AGENT_CLINIT_METHOD + " method failed. Enum type expected {}", ctClass.getName());
        }
        return false;
    }

    private static boolean isEnumReordered(CtClass ctClass, Class<?> originalClass) {
        if (!ctClass.isEnum() || originalClass == null || !originalClass.isEnum()) {
            return false;
        }

        // Old order from runtime (original class)
        Enum<?>[] oldConsts = (Enum<?>[]) originalClass.getEnumConstants();
        List<String> oldOrder = new ArrayList<>();
        for (Enum<?> e : oldConsts) {
            oldOrder.add(e.name());
        }

        List<String> newOrder = new ArrayList<>();
        try {
            for (CtField f : ctClass.getDeclaredFields()) {
                int mod = f.getModifiers();
                boolean looksLikeConst = Modifier.isStatic(mod) && Modifier.isFinal(mod) && f.getType().getName().equals(ctClass.getName());
                if (looksLikeConst) {
                    newOrder.add(f.getName());
                }
            }
        } catch (NotFoundException ex) {
            return true;
        }

        for (int i = 0; i < newOrder.size() && i < oldOrder.size(); i++) {
            if (!newOrder.get(i).equals(oldOrder.get(i))) {
                return true;
            }
        }

        return false;
    }


    private static boolean isSyntheticClass(Class<?> classBeingRedefined) {
        return classBeingRedefined.getSimpleName().contains("$$_javassist")
                || classBeingRedefined.getSimpleName().contains("$$_jvst")
                || Proxy.isProxyClass(classBeingRedefined)
                || classBeingRedefined.getSimpleName().contains("$$");
    }


}
