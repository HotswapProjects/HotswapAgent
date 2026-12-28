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

import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.hotswap.agent.annotation.LoadEvent;
import org.hotswap.agent.annotation.OnClassLoadEvent;
import org.hotswap.agent.annotation.Plugin;
import org.hotswap.agent.javassist.CannotCompileException;
import org.hotswap.agent.javassist.CtClass;
import org.hotswap.agent.javassist.CtConstructor;
import org.hotswap.agent.javassist.CtField;
import org.hotswap.agent.javassist.CtMethod;
import org.hotswap.agent.javassist.NotFoundException;
import org.hotswap.agent.javassist.bytecode.AccessFlag;
import org.hotswap.agent.javassist.bytecode.BadBytecode;
import org.hotswap.agent.javassist.bytecode.CodeAttribute;
import org.hotswap.agent.javassist.bytecode.CodeIterator;
import org.hotswap.agent.javassist.bytecode.ConstPool;
import org.hotswap.agent.javassist.bytecode.Descriptor;
import org.hotswap.agent.javassist.bytecode.MethodInfo;
import org.hotswap.agent.javassist.bytecode.Opcode;
import org.hotswap.agent.javassist.bytecode.analysis.ControlFlow;
import org.hotswap.agent.javassist.bytecode.analysis.ControlFlow.Block;
import org.hotswap.agent.logging.AgentLogger;
import org.hotswap.agent.util.clinit.InstanceInitializer;
import org.hotswap.agent.util.clinit.InstanceInitializer.Range;

/**
 * InstanceInitPlugin initializes new instance fields of the existing instances after class redefinition.
 * <p>
 * DCEVM leaves a new instance field (or a field whose type changed) zero in the existing instances. The new fields
 * initialized by a statement <code>this.field = expression;</code>, the same in every constructor, get the method
 * {@value #INIT_METHOD} with these statements, see {@link InstanceInitializer}. JBR reports the instances it updated to
 * the new layout of the class, {@link InstanceInitCommand} calls the method on them. The constructors themselves are
 * not run.
 *
 * @author Vladimir Dvorak
 */
@Plugin(name = "InstanceInitPlugin",
        description = "Initialize new instance fields of existing instances (left empty by DCEVM) with their initializers from the constructors.",
        testedVersions = {"JBR"})
public class InstanceInitPlugin {

    private static AgentLogger LOGGER = AgentLogger.getLogger(InstanceInitPlugin.class);

    /**
     * Method running the initializers of new instance fields on an existing instance. JBR collects the instances, which
     * it updates to the new layout of a class declaring the method, the agent calls the method on them.
     */
    static final String INIT_METHOD = "$$ha$init";

    @OnClassLoadEvent(classNameRegexp = ".*", events = LoadEvent.REDEFINE)
    public static void patch(final CtClass ctClass, final Class<?> originalClass) {
        if (originalClass == null || ctClass.isInterface() || ClassInitPlugin.isSyntheticClass(originalClass)) {
            return;
        }
        try {
            removeInitMethod(ctClass);
            Set<String> fields = newFields(ctClass, originalClass);
            if (!fields.isEmpty()) {
                addInitMethod(ctClass, fields);
            }
        } catch (Exception e) {
            LOGGER.error("Initializers of new fields of class {} not added.", e, ctClass.getName());
        }
    }

    /**
     * @return the instance fields of the new version which are new or whose type changed between a primitive type and
     * another type. JBR allows {@value #INIT_METHOD} to write a final field.
     */
    static Set<String> newFields(CtClass ctClass, Class<?> originalClass) {
        Set<String> fields = new LinkedHashSet<>();
        for (CtField field : ctClass.getDeclaredFields()) {
            int flags = field.getFieldInfo2().getAccessFlags();
            if ((flags & (AccessFlag.STATIC | AccessFlag.SYNTHETIC)) != 0 || !canBeInitialized(field.getSignature())) {
                continue;
            }
            try {
                Field originalField = originalClass.getDeclaredField(field.getName());
                if (!Modifier.isStatic(originalField.getModifiers())
                        && (descriptor(originalField.getType()).equals(field.getSignature())
                            // DCEVM copies the reference if it is compatible with the new type, null otherwise
                            || !originalField.getType().isPrimitive() && !isPrimitive(field.getSignature()))) {
                    continue;
                }
            } catch (NoSuchFieldException e) {
                // added
            }
            fields.add(field.getName());
        }
        return fields;
    }

    /**
     * The statements initializing fields, the same in all constructors which do not call another constructor of the
     * class.
     */
    static final class Initializers {
        // the first constructor calling the super constructor
        final MethodInfo constructor;
        // field -> its initializer in the constructor, in the order of the code
        final Map<String, Range> statements;

        Initializers(MethodInfo constructor, Map<String, Range> statements) {
            this.constructor = constructor;
            this.statements = statements;
        }
    }

    /**
     * @param fields names of new instance fields of the class
     * @return the statements <code>this.field = expression;</code> which initialize the fields in all constructors
     * which do not call another constructor of the class, see {@link InstanceInitializer}. The first assignment of a
     * field counts, if it runs on every path to the end of the constructor. A statement reading a new field which the
     * constructor assigned before by a statement left out is left out as well.
     */
    static Initializers initializers(CtClass ctClass, Set<String> fields) throws CannotCompileException {
        MethodInfo first = null;
        List<ConstructorCode> constructors = new ArrayList<>();
        Map<String, Range> statements = null;
        for (CtConstructor constructor : ctClass.getDeclaredConstructors()) {
            if (!constructor.callsSuper()) {
                continue;
            }
            ConstructorCode code = ConstructorCode.scan(ctClass, constructor.getMethodInfo2(), fields);
            Map<String, Range> found = new LinkedHashMap<>();
            if (code != null) {
                constructors.add(code);
                try {
                    code.findInitializers(fields);
                } catch (BadBytecode e) {
                    LOGGER.debug("Constructor of {} not understood.", e, ctClass.getName());
                    code.initializers.clear();
                }
                for (Map.Entry<String, Range> entry : code.initializers.entrySet()) {
                    if (!entry.getValue().isDefault()) {
                        found.put(entry.getKey(), entry.getValue());
                    }
                }
            }
            if (statements == null) {
                first = constructor.getMethodInfo2();
                statements = found;
            } else {
                for (Iterator<Map.Entry<String, Range>> it = statements.entrySet().iterator(); it.hasNext(); ) {
                    Map.Entry<String, Range> entry = it.next();
                    Range other = found.get(entry.getKey());
                    if (other == null || !other.isSame(entry.getValue())) {
                        it.remove();
                    }
                }
            }
        }
        if (first == null) {
            return null;
        }
        if (!statements.isEmpty()) {
            removeReadsOfLeftOut(ctClass, fields, constructors, statements);
        }
        return new Initializers(first, statements);
    }

    /**
     * Leave out the statements reading a new field which the constructor assigned before by a statement which is left
     * out, e.g. <code>this.repo = repo; this.helper = new Helper(this.repo);</code>: the helper would get null. Repeat
     * until no statement is left out, the field of a left out statement is not initialized either.
     */
    private static void removeReadsOfLeftOut(CtClass ctClass, Set<String> fields, List<ConstructorCode> constructors,
                                             Map<String, Range> statements) {
        boolean removed;
        do {
            removed = false;
            for (Iterator<String> it = statements.keySet().iterator(); it.hasNext(); ) {
                String field = it.next();
                for (ConstructorCode code : constructors) {
                    String read = code.readOfLeftOut(field, fields, statements);
                    if (read != null) {
                        LOGGER.debug("Field {}.{} is not initialized, its initializer reads the field {} which is not "
                                + "initialized.", ctClass.getName(), field, read);
                        it.remove();
                        removed = true;
                        break;
                    }
                }
            }
        } while (removed);
    }

    /**
     * The assignments of instance fields in a constructor.
     */
    private static final class ConstructorCode {
        private final CtClass ctClass;
        private final MethodInfo constructor;
        // field -> positions of its assignments, in the order of the code
        final Map<String, List<Integer>> assignments = new HashMap<>();
        final List<Integer> returns = new ArrayList<>();
        // field -> its first assignment if it is an initializer, also of the default value, in the order of the code
        final Map<String, Range> initializers = new LinkedHashMap<>();
        private ControlFlow flow;

        private ConstructorCode(CtClass ctClass, MethodInfo constructor) {
            this.ctClass = ctClass;
            this.constructor = constructor;
        }

        /**
         * @return the assignments of the fields in the constructor, null if the code is not understood
         */
        static ConstructorCode scan(CtClass ctClass, MethodInfo constructor, Set<String> fields) {
            ConstructorCode result = new ConstructorCode(ctClass, constructor);
            CodeAttribute code = constructor.getCodeAttribute();
            if (code == null) {
                return result;
            }
            ConstPool cp = constructor.getConstPool();
            CodeIterator it = code.iterator();
            try {
                while (it.hasNext()) {
                    int pos = it.next();
                    int opcode = it.byteAt(pos);
                    if (opcode == Opcode.RETURN) {
                        result.returns.add(pos);
                    } else if (opcode == Opcode.PUTFIELD) {
                        int index = it.u16bitAt(pos + 1);
                        String name = cp.getFieldrefName(index);
                        if (fields.contains(name) && cp.getFieldrefClassName(index).equals(ctClass.getName())) {
                            result.assignments.computeIfAbsent(name, k -> new ArrayList<>()).add(pos);
                        }
                    }
                }
            } catch (BadBytecode e) {
                LOGGER.debug("Constructor of {} not understood.", e, ctClass.getName());
                return null;
            }
            return result;
        }

        /**
         * Find the initializers of the fields, see {@link InstanceInitializer#find}.
         */
        void findInitializers(Set<String> fields) throws BadBytecode {
            Map<String, Integer> firstAssignments = new HashMap<>();
            for (Map.Entry<String, List<Integer>> entry : assignments.entrySet()) {
                firstAssignments.put(entry.getKey(), entry.getValue().get(0));
            }
            for (Map.Entry<String, Range> entry : InstanceInitializer.find(constructor, ctClass.getName(), fields,
                    firstAssignments).entrySet()) {
                if (alwaysFirst(entry.getKey(), entry.getValue().getStart())) {
                    initializers.put(entry.getKey(), entry.getValue());
                }
            }
        }

        /**
         * @param field      a field whose initializer is copied
         * @param statements the initializers copied
         * @return a new field the initializer of the field reads, which is assigned before in the constructor and not
         * initialized: its assignment is not copied and does not assign the default value. Null if there is none.
         */
        String readOfLeftOut(String field, Set<String> fields, Map<String, Range> statements) {
            Range statement = initializers.get(field);
            Set<String> reads;
            try {
                reads = InstanceInitializer.reads(constructor, statement, ctClass.getName(), fields);
            } catch (BadBytecode e) {
                return field;
            }
            for (String read : reads) {
                int before = 0;
                for (int pos : assignments.getOrDefault(read, Collections.<Integer>emptyList())) {
                    if (pos < statement.getStart()) {
                        before++;
                    }
                }
                if (before == 0) {
                    // the constructor reads the default value too
                    continue;
                }
                Range first = initializers.get(read);
                if (before > 1 || first == null || !first.isDefault() && !statements.containsKey(read)) {
                    return read;
                }
            }
            return null;
        }

        /**
         * @param start position of the first instruction of the first assignment of the field, the code of the
         *              assignment is entered at its start only
         * @return true if every path from the start of the constructor to a return passes the first assignment, and no
         * other assignment of the field can run before it
         */
        boolean alwaysFirst(String field, int start) throws BadBytecode {
            if (flow == null) {
                flow = new ControlFlow(ctClass, constructor);
            }
            return InstanceInitPlugin.alwaysFirst(flow, start, assignments.get(field), returns);
        }
    }

    /**
     * @param start       position of the first instruction (aload_0) of the first assignment of the field, the code
     *                    from start to the assignment is entered at its start only, it may branch inside
     * @param assignments positions of all assignments of the field, the first one first
     * @param returns     positions of the return instructions
     * @return true if every path from the start of the constructor to a return passes the first assignment, no
     * other assignment of the field can run before it and the first assignment cannot run again, e.g. in a loop
     */
    private static boolean alwaysFirst(ControlFlow flow, int start, List<Integer> assignments, List<Integer> returns) {
        Block[] blocks = flow.basicBlocks();
        // the block where the assignment starts, it runs to the end once entered
        Block assignment = blockAt(blocks, start);
        if (assignment == null) {
            return false;
        }
        Set<Block> stops = new HashSet<>();
        for (int pos : returns) {
            stops.add(blockAt(blocks, pos));
        }
        for (int pos : assignments.subList(1, assignments.size())) {
            stops.add(blockAt(blocks, pos));
        }
        stops.remove(assignment);
        // blocks reached without running the first assignment
        Set<Block> visited = new HashSet<>();
        Deque<Block> queue = new ArrayDeque<>();
        queue.add(blocks[0]);
        while (!queue.isEmpty()) {
            Block block = queue.poll();
            if (!visited.add(block)) {
                continue;
            }
            if (stops.contains(block)) {
                return false;
            }
            // an exception may be thrown before the assignment in its own block
            for (ControlFlow.Catcher catcher : block.catchers()) {
                queue.add(catcher.block());
            }
            if (block != assignment) {
                for (int i = 0; i < block.exits(); i++) {
                    queue.add(block.exit(i));
                }
            }
        }
        return !reachesAgain(blocks, assignment, assignments.get(0));
    }

    /**
     * @param assignment the block where the assignment starts, it is entered at its start only
     * @param putfield   position of the assignment
     * @return true if the start of the assignment can be reached again after the assignment
     */
    private static boolean reachesAgain(Block[] blocks, Block assignment, int putfield) {
        Set<Block> visited = new HashSet<>();
        Deque<Block> queue = new ArrayDeque<>();
        queue.add(blockAt(blocks, putfield));
        while (!queue.isEmpty()) {
            Block block = queue.poll();
            if (!visited.add(block)) {
                continue;
            }
            for (int i = 0; i < block.exits(); i++) {
                if (block.exit(i) == assignment) {
                    return true;
                }
                queue.add(block.exit(i));
            }
            for (ControlFlow.Catcher catcher : block.catchers()) {
                if (catcher.block() == assignment) {
                    return true;
                }
                queue.add(catcher.block());
            }
        }
        return false;
    }

    private static Block blockAt(Block[] blocks, int pos) {
        for (Block block : blocks) {
            if (block.position() <= pos && pos < block.position() + block.length()) {
                return block;
            }
        }
        return null;
    }

    /**
     * Add the method {@value #INIT_METHOD} which runs the initializers of the fields found in the constructors.
     *
     * @param fields names of new instance fields
     * @return true if the method was added
     */
    static boolean addInitMethod(CtClass ctClass, Set<String> fields) throws CannotCompileException, BadBytecode {
        if (declaresInitMethod(ctClass)) {
            LOGGER.debug("Class {} declares " + INIT_METHOD + " itself, its new instance fields are not initialized.",
                    ctClass.getName());
            return false;
        }
        Initializers initializers = initializers(ctClass, fields);
        if (initializers == null || initializers.statements.isEmpty()) {
            return false;
        }
        MethodInfo method = InstanceInitializer.copy(initializers.constructor, initializers.statements.values(),
                INIT_METHOD, AccessFlag.PRIVATE | AccessFlag.SYNTHETIC);
        method.rebuildStackMapIf6(ctClass.getClassPool(), ctClass.getClassFile2());
        ctClass.addMethod(CtMethod.make(method, ctClass));
        LOGGER.debug("New fields {}.{} will be initialized by " + INIT_METHOD + " in existing instances.",
                ctClass.getName(), initializers.statements.keySet());
        return true;
    }

    private static boolean declaresInitMethod(CtClass ctClass) {
        for (MethodInfo method : ctClass.getClassFile2().getMethods()) {
            if (method.getName().equals(INIT_METHOD) && method.getDescriptor().equals("()V")) {
                return true;
            }
        }
        return false;
    }

    /**
     * Remove the method added to the previous version, the class file of a redefinition may come from the loaded class.
     * A method of the application with the same name is kept.
     */
    private static void removeInitMethod(CtClass ctClass) throws NotFoundException {
        for (CtMethod method : ctClass.getDeclaredMethods(INIT_METHOD)) {
            if ((method.getMethodInfo2().getAccessFlags() & AccessFlag.SYNTHETIC) != 0
                    && method.getSignature().equals("()V")) {
                ctClass.removeMethod(method);
            }
        }
    }

    private static boolean isPrimitive(String descriptor) {
        return descriptor.length() == 1;
    }

    /**
     * @return true if the field may get an initial value: a primitive, a class or an array type
     */
    private static boolean canBeInitialized(String fieldDescriptor) {
        return isPrimitive(fieldDescriptor) ? "ZBCSIJFD".contains(fieldDescriptor)
                : fieldDescriptor.charAt(0) == 'L' || fieldDescriptor.charAt(0) == '[';
    }

    private static String descriptor(Class<?> type) {
        if (type.isPrimitive()) {
            return Descriptor.of(type.getName());
        }
        if (type.isArray()) {
            return type.getName().replace('.', '/');
        }
        return "L" + type.getName().replace('.', '/') + ";";
    }
}
