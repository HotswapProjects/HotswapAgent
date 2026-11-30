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

import org.hotswap.agent.annotation.ClassInitVersion;
import org.hotswap.agent.annotation.LoadEvent;
import org.hotswap.agent.annotation.OnClassLoadEvent;
import org.hotswap.agent.annotation.Plugin;
import org.hotswap.agent.command.Command;
import org.hotswap.agent.config.PluginConfiguration;
import org.hotswap.agent.config.PluginManager;
import org.hotswap.agent.javassist.CannotCompileException;
import org.hotswap.agent.javassist.CtClass;
import org.hotswap.agent.javassist.CtConstructor;
import org.hotswap.agent.javassist.CtField;
import org.hotswap.agent.javassist.CtMethod;
import org.hotswap.agent.javassist.Modifier;
import org.hotswap.agent.javassist.NotFoundException;
import org.hotswap.agent.javassist.bytecode.AnnotationsAttribute;
import org.hotswap.agent.javassist.bytecode.BadBytecode;
import org.hotswap.agent.javassist.bytecode.ConstPool;
import org.hotswap.agent.javassist.bytecode.annotation.Annotation;
import org.hotswap.agent.javassist.bytecode.annotation.LongMemberValue;
import org.hotswap.agent.javassist.expr.ExprEditor;
import org.hotswap.agent.javassist.expr.FieldAccess;
import org.hotswap.agent.logging.AgentLogger;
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
     */
    private enum StaticFields {
        // added fields
        NEW,
        // added fields and fields with a changed initializer
        CHANGED,
        // all fields
        ALL
    }

    public static boolean reloadFlag;

    @OnClassLoadEvent(classNameRegexp = ".*", events = LoadEvent.REDEFINE)
    public static void patch(final CtClass ctClass, final ClassLoader classLoader, final Class<?> originalClass) throws IOException, CannotCompileException, NotFoundException {
        boolean scheduled = false;
        try {
            scheduled = doPatch(ctClass, classLoader, originalClass);
        } finally {
            if (!scheduled) {
                reloadFlag = false;
            }
        }
    }

    /**
     * @return true if a command, which resets the reloadFlag, is scheduled
     */
    private static boolean doPatch(final CtClass ctClass, final ClassLoader classLoader, final Class<?> originalClass) throws CannotCompileException {

        if (isSyntheticClass(originalClass)) {
            return false;
        }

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
        Change change = registry.getChange(originalClass);
        Difference difference = change != null && change.getBefore() != null
                ? compare(change, ctClass, originalClass, enumReordered) : null;

        CtConstructor clinit = ctClass.getClassInitializer();

        if (clinit == null) {
            String report = report(className, difference, Collections.<String>emptySet(), Collections.<String>emptySet(), false);
            if (change != null && report != null) {
                change.setOnRedefined(() -> LOGGER.reload(report));
            }
            return false;
        }

        LOGGER.debug("Adding " + HOTSWAP_AGENT_CLINIT_METHOD + " to class: {}", className);
        CtConstructor haClinit = new CtConstructor(clinit, ctClass, null);
        haClinit.getMethodInfo().setName(HOTSWAP_AGENT_CLINIT_METHOD);
        haClinit.setModifiers(Modifier.PUBLIC | Modifier.STATIC);
        ctClass.addConstructor(haClinit);

        final StaticFields mode = staticFields(classLoader);
        final boolean all = mode == StaticFields.ALL;
        // all runs also the code which writes no field
        final boolean reinitializeStatics[] = new boolean[] { all };
        final Set<String> reinitialized = new TreeSet<>();
        // a write to a field of another class is taken for an added field, which is kept where nothing new is asked for
        final boolean foreignFields = mode == StaticFields.NEW
                || mode == StaticFields.CHANGED && change != null && difference == null;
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

        String report = change != null ? report(className, difference, reinitialized,
                code != null && !all ? staleFields(code, reinitialized, originalClass) : Collections.<String>emptySet(), all) : null;

        long version = change != null ? change.getVersion() : StaticInitializerRegistry.nextVersion();
        addVersion(haClinit, version);
        if (change != null) {
            change.setMarked();
        }

        if (!reinitializeStatics[0] && change == null) {
            return false;
        }
        PluginManager.getInstance().getScheduler().scheduleCommandOnClassesRedefinedOrTimeout(
                new InitCommand(classLoader, className, version, reinitializeStatics[0], change, report), 150);
                // Hack : init must be called after dependant class redefinition. Since the class can
                // be proxied, the class init must be scheduled after proxy redefinition. Currently proxy
                // redefinition (in ProxyPlugin) is scheduled with 100ms delay, therefore we use delay 150ms.
        return true;
    }

    /**
     * Runs when the class should be redefined already.
     */
    private static class InitCommand implements Command {
        private final ClassLoader classLoader;
        private final String className;
        private final long version;
        private final boolean initialize;
        private final Change change;
        private final String report;

        InitCommand(ClassLoader classLoader, String className, long version, boolean initialize, Change change, String report) {
            this.classLoader = classLoader;
            this.className = className;
            this.version = version;
            this.initialize = initialize;
            this.change = change;
            this.report = report;
        }

        @Override
        public void executeCommand() {
            try {
                Class<?> clazz = classLoader.loadClass(className);
                Method m;
                try {
                    m = clazz.getDeclaredMethod(HOTSWAP_AGENT_CLINIT_METHOD, new Class[] {});
                } catch (NoSuchMethodException e) {
                    LOGGER.debug("Class {} was not redefined, its static fields are not initialized", className);
                    return;
                }
                long current = currentVersion(m);
                if (current != UNKNOWN_VERSION && current < version) {
                    LOGGER.debug("Class {} was not redefined, its static fields are not initialized", className);
                    return;
                }
                StaticInitializerRegistry registry = PluginManager.getInstance().getHotswapTransformer().getStaticInitializers();
                if (initialize) {
                    m.setAccessible(true);
                    m.invoke(null, new Object[] {});
                    LOGGER.debug("Initializer {} invoked for class {}", HOTSWAP_AGENT_CLINIT_METHOD, className);
                }
                if (change != null) {
                    if (current == version) {
                        registry.applied(classLoader, className, change);
                    } else if (current == UNKNOWN_VERSION) {
                        registry.discard(classLoader, className, change);
                    }
                }
                // otherwise redefined again meanwhile, that redefinition reports both changes
                if (report != null && current == version) {
                    LOGGER.reload(report);
                }
            } catch (Exception e) {
                LOGGER.error("Error initializing redefined class {}", e, className);
            } finally {
                reloadFlag = false;
            }
        }
    }

    private static final long UNKNOWN_VERSION = -1;

    private static void addVersion(CtConstructor haClinit, long version) {
        ConstPool constPool = haClinit.getMethodInfo().getConstPool();
        Annotation annotation = new Annotation(ClassInitVersion.class.getName(), constPool);
        annotation.addMemberValue("value", new LongMemberValue(version, constPool));
        AnnotationsAttribute attribute = new AnnotationsAttribute(constPool, AnnotationsAttribute.visibleTag);
        attribute.addAnnotation(annotation);
        haClinit.getMethodInfo().addAttribute(attribute);
    }

    /**
     * @return version of the class or UNKNOWN_VERSION, e.g. when its class loader does not see the annotation
     */
    private static long currentVersion(Method method) {
        try {
            ClassInitVersion version = method.getAnnotation(ClassInitVersion.class);
            return version != null ? version.value() : UNKNOWN_VERSION;
        } catch (LinkageError e) {
            return UNKNOWN_VERSION;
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

    private static StaticFields staticFields(ClassLoader classLoader) {
        PluginConfiguration configuration = PluginManager.getInstance().getPluginConfiguration(classLoader);
        String value = configuration != null ? configuration.getProperty(STATIC_FIELDS_PROPERTY) : null;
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
     * @return one line to log or null
     */
    private static String report(String className, Difference difference, Set<String> reinitialized, Set<String> stale, boolean all) {
        if (difference == null) {
            return reinitialized.isEmpty() ? null
                    : "Static initializer of class " + className + " redefined, fields reinitialized: " + reinitialized + ".";
        }
        if (difference.isEmpty() && reinitialized.isEmpty()) {
            return null;
        }
        Set<String> restart = new TreeSet<>(difference.getRestart());
        restart.addAll(difference.getChanged());
        restart.removeAll(reinitialized);

        StringBuilder report = new StringBuilder("Static initializer of class ").append(className).append(" changed");
        if (!reinitialized.isEmpty()) {
            report.append(", fields reinitialized: ").append(reinitialized);
        }
        if (!restart.isEmpty()) {
            report.append(", fields not reinitialized: ").append(restart);
        }
        if (!stale.isEmpty()) {
            report.append(", fields initialized from the previous values: ").append(stale);
        }
        if (reinitialized.isEmpty() && restart.isEmpty()) {
            report.append(" outside of the initializers of fields");
        }
        report.append('.');
        if (!restart.isEmpty() || !stale.isEmpty() || difference.isRestChanged() && !all) {
            report.append(" Restart is recommended.");
        }
        return report.toString();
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
