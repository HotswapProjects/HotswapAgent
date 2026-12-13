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

/**
 * InstanceInitPlugin initializes new instance fields of the existing instances after class redefinition.
 * <p>
 * DCEVM leaves a new instance field (or a field whose type changed) zero in the existing instances. JBR stores a
 * different value if the new version of the class declares a static field {@value #FIELD_INIT_PREFIX}&lt;name&gt; with
 * a ConstantValue attribute. The plugin adds these fields for the new fields which are initialized by a constant in
 * every constructor: <code>int count = 10;</code>, <code>String name = "abc";</code>, <code>Integer boxed = 10;</code>.
 * The constructors themselves are not run.
 *
 * @author Vladimir Dvorak
 */
@Plugin(name = "InstanceInitPlugin",
        description = "Initialize new instance fields of existing instances (left empty by DCEVM) with the constants they are initialized with in constructors.",
        testedVersions = {"JBR"})
public class InstanceInitPlugin {

    private static AgentLogger LOGGER = AgentLogger.getLogger(InstanceInitPlugin.class);

    /**
     * Prefix of the static field carrying the initial value of a new instance field, recognized by JBR.
     */
    static final String FIELD_INIT_PREFIX = "$$ha$fld_init$";

    private static final String STRING_DESCRIPTOR = "Ljava/lang/String;";

    // descriptor of a box class -> descriptor of its primitive type
    private static final Map<String, String> BOXES = new HashMap<>();

    static {
        BOXES.put("Ljava/lang/Boolean;", "Z");
        BOXES.put("Ljava/lang/Byte;", "B");
        BOXES.put("Ljava/lang/Character;", "C");
        BOXES.put("Ljava/lang/Short;", "S");
        BOXES.put("Ljava/lang/Integer;", "I");
        BOXES.put("Ljava/lang/Long;", "J");
        BOXES.put("Ljava/lang/Float;", "F");
        BOXES.put("Ljava/lang/Double;", "D");
    }

    @OnClassLoadEvent(classNameRegexp = ".*", events = LoadEvent.REDEFINE)
    public static void patch(final CtClass ctClass, final Class<?> originalClass) {
        if (originalClass == null || ctClass.isInterface() || ClassInitPlugin.isSyntheticClass(originalClass)) {
            return;
        }
        try {
            Set<String> fields = newFields(ctClass, originalClass);
            if (fields.isEmpty()) {
                return;
            }
            addMarkers(ctClass, initialValues(ctClass, fields));
        } catch (Exception e) {
            LOGGER.error("Initial values of new fields of class {} not found.", e, ctClass.getName());
        }
    }

    /**
     * @return the instance fields of the new version which are new or whose type changed, of a type which can be
     * initialized: primitive, String or box
     */
    static Set<String> newFields(CtClass ctClass, Class<?> originalClass) {
        Set<String> fields = new LinkedHashSet<>();
        for (CtField field : ctClass.getDeclaredFields()) {
            int flags = field.getFieldInfo2().getAccessFlags();
            if ((flags & (AccessFlag.STATIC | AccessFlag.SYNTHETIC)) != 0 || markerDescriptor(field) == null) {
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
     * @param fields names of instance fields of the class
     * @return the constant each field is initialized with in all constructors which do not call another constructor
     * of the class, by field name. Integer for int, short, byte, char and boolean, Long, Float, Double or String. Boxed
     * fields are given the value of the primitive type. A field initialized differently is left out.
     */
    static Map<String, Object> initialValues(CtClass ctClass, Set<String> fields) throws CannotCompileException {
        Map<String, Object> values = null;
        for (CtConstructor constructor : ctClass.getDeclaredConstructors()) {
            if (!constructor.callsSuper()) {
                // the fields are initialized by the called constructor
                continue;
            }
            Map<String, Object> constructorValues = initialValues(ctClass, constructor.getMethodInfo2(), fields);
            if (values == null) {
                values = constructorValues;
            } else {
                values.entrySet().retainAll(constructorValues.entrySet());
            }
        }
        return values != null ? values : Collections.<String, Object>emptyMap();
    }

    /**
     * @return the constants the fields are first assigned in the constructor, if the assignment runs on every path to a
     * normal return and no other assignment of the field can run before it
     */
    private static Map<String, Object> initialValues(CtClass ctClass, MethodInfo constructor, Set<String> fields) {
        Map<String, Object> values = new LinkedHashMap<>();
        CodeAttribute code = constructor.getCodeAttribute();
        if (code == null) {
            return values;
        }
        ConstPool cp = constructor.getConstPool();
        // field -> positions of its assignments, in the order of the code
        Map<String, List<Integer>> assignments = new HashMap<>();
        // field -> the constant of the first assignment and the position of its aload_0
        Map<String, Object> candidates = new LinkedHashMap<>();
        Map<String, Integer> starts = new HashMap<>();
        List<Integer> returns = new ArrayList<>();
        CodeIterator it = code.iterator();
        // positions of the three previous instructions, -1 if none
        int[] previous = {-1, -1, -1};
        try {
            while (it.hasNext()) {
                int pos = it.next();
                int opcode = it.byteAt(pos);
                if (opcode == Opcode.RETURN) {
                    returns.add(pos);
                } else if (opcode == Opcode.PUTFIELD) {
                    int index = it.u16bitAt(pos + 1);
                    String name = cp.getFieldrefName(index);
                    if (fields.contains(name) && cp.getFieldrefClassName(index).equals(ctClass.getName())) {
                        List<Integer> positions = assignments.computeIfAbsent(name, k -> new ArrayList<>());
                        positions.add(pos);
                        if (positions.size() == 1) {
                            int[] start = new int[1];
                            Object value = assignedConstant(it, cp, previous, cp.getFieldrefType(index), start);
                            if (value != null) {
                                candidates.put(name, value);
                                starts.put(name, start[0]);
                            }
                        }
                    }
                }
                previous[2] = previous[1];
                previous[1] = previous[0];
                previous[0] = pos;
            }
            if (candidates.isEmpty()) {
                return values;
            }
            ControlFlow flow = new ControlFlow(ctClass, constructor);
            for (Map.Entry<String, Object> candidate : candidates.entrySet()) {
                String name = candidate.getKey();
                if (alwaysFirst(flow, starts.get(name), assignments.get(name), returns)) {
                    values.put(name, candidate.getValue());
                } else {
                    LOGGER.debug("Field {}.{} is not always initialized to {}.", ctClass.getName(), name, candidate.getValue());
                }
            }
        } catch (BadBytecode e) {
            LOGGER.debug("Constructor of {} not understood.", e, ctClass.getName());
            return new HashMap<>();
        }
        return values;
    }

    /**
     * @param start       position of the aload_0 of the first assignment of the field
     * @param assignments positions of all assignments of the field, the first one first
     * @param returns     positions of the return instructions
     * @return true if every path from the start of the constructor to a return passes the first assignment, and no
     * other assignment of the field can run before it
     */
    private static boolean alwaysFirst(ControlFlow flow, int start, List<Integer> assignments, List<Integer> returns) {
        Block[] blocks = flow.basicBlocks();
        Block assignment = blockAt(blocks, assignments.get(0));
        if (assignment == null || blockAt(blocks, start) != assignment) {
            // a jump into the middle of the assignment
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
        return true;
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
     * Recognize <code>aload_0; constant; [Box.valueOf]; putfield</code>.
     *
     * @param start receives the position of aload_0
     * @return the constant of the primitive type of the marker or null
     */
    private static Object assignedConstant(CodeIterator it, ConstPool cp, int[] previous, String fieldDescriptor, int[] start) {
        String markerDescriptor = markerDescriptor(fieldDescriptor);
        if (markerDescriptor == null) {
            return null;
        }
        int i = 0;
        if (BOXES.containsKey(fieldDescriptor)) {
            int pos = previous[i++];
            if (pos < 0 || it.byteAt(pos) != Opcode.INVOKESTATIC) {
                return null;
            }
            int index = it.u16bitAt(pos + 1);
            if (cp.getTag(index) != ConstPool.CONST_Methodref
                    || !Descriptor.toJvmName(cp.getMethodrefClassName(index)).equals(fieldDescriptor.substring(1, fieldDescriptor.length() - 1))
                    || !cp.getMethodrefName(index).equals("valueOf")
                    || !cp.getMethodrefType(index).equals("(" + markerDescriptor + ")" + fieldDescriptor)) {
                return null;
            }
        }
        int constantPos = previous[i++];
        if (constantPos < 0 || previous[i] < 0 || it.byteAt(previous[i]) != Opcode.ALOAD_0) {
            return null;
        }
        start[0] = previous[i];
        Object value = constant(it, cp, constantPos);
        return value != null && sameKind(value, markerDescriptor) ? value : null;
    }

    /**
     * @return the value pushed by a constant instruction or null
     */
    private static Object constant(CodeIterator it, ConstPool cp, int pos) {
        int opcode = it.byteAt(pos);
        switch (opcode) {
            case Opcode.ICONST_M1:
            case Opcode.ICONST_0:
            case Opcode.ICONST_1:
            case Opcode.ICONST_2:
            case Opcode.ICONST_3:
            case Opcode.ICONST_4:
            case Opcode.ICONST_5:
                return opcode - Opcode.ICONST_0;
            case Opcode.LCONST_0:
            case Opcode.LCONST_1:
                return (long) (opcode - Opcode.LCONST_0);
            case Opcode.FCONST_0:
            case Opcode.FCONST_1:
            case Opcode.FCONST_2:
                return (float) (opcode - Opcode.FCONST_0);
            case Opcode.DCONST_0:
            case Opcode.DCONST_1:
                return (double) (opcode - Opcode.DCONST_0);
            case Opcode.BIPUSH:
                return it.signedByteAt(pos + 1);
            case Opcode.SIPUSH:
                return it.s16bitAt(pos + 1);
            case Opcode.LDC:
                return constantPoolValue(cp, it.byteAt(pos + 1));
            case Opcode.LDC_W:
            case Opcode.LDC2_W:
                return constantPoolValue(cp, it.u16bitAt(pos + 1));
            default:
                return null;
        }
    }

    private static Object constantPoolValue(ConstPool cp, int index) {
        switch (cp.getTag(index)) {
            case ConstPool.CONST_Integer:
                return cp.getIntegerInfo(index);
            case ConstPool.CONST_Long:
                return cp.getLongInfo(index);
            case ConstPool.CONST_Float:
                return cp.getFloatInfo(index);
            case ConstPool.CONST_Double:
                return cp.getDoubleInfo(index);
            case ConstPool.CONST_String:
                return cp.getStringInfo(index);
            default:
                return null;
        }
    }

    private static boolean sameKind(Object value, String markerDescriptor) {
        switch (markerDescriptor.charAt(0)) {
            case 'I':
            case 'S':
            case 'B':
            case 'C':
            case 'Z':
                return value instanceof Integer;
            case 'J':
                return value instanceof Long;
            case 'F':
                return value instanceof Float;
            case 'D':
                return value instanceof Double;
            default:
                return value instanceof String;
        }
    }

    /**
     * Add the static fields with the initial values for JBR, unless the value is the default one.
     */
    static void addMarkers(CtClass ctClass, Map<String, Object> values) throws CannotCompileException, NotFoundException {
        for (Map.Entry<String, Object> entry : values.entrySet()) {
            String name = entry.getKey();
            Object value = entry.getValue();
            CtField field = ctClass.getDeclaredField(name);
            String markerDescriptor = markerDescriptor(field);
            if (!BOXES.containsKey(field.getSignature()) && isZero(value)) {
                // the default value
                continue;
            }
            String markerName = FIELD_INIT_PREFIX + name;
            if (isDeclared(ctClass, markerName)) {
                LOGGER.debug("Field {}.{} exists already.", ctClass.getName(), markerName);
                continue;
            }
            CtField marker = new CtField(Descriptor.toCtClass(markerDescriptor, ctClass.getClassPool()), markerName, ctClass);
            marker.getFieldInfo2().setAccessFlags(AccessFlag.PRIVATE | AccessFlag.STATIC | AccessFlag.FINAL | AccessFlag.SYNTHETIC);
            ctClass.addField(marker, initializer(value));
            LOGGER.debug("New field {}.{} will be initialized to {} in existing instances.", ctClass.getName(), name, value);
        }
    }

    private static CtField.Initializer initializer(Object value) {
        if (value instanceof Integer) {
            return CtField.Initializer.constant((Integer) value);
        } else if (value instanceof Long) {
            return CtField.Initializer.constant((Long) value);
        } else if (value instanceof Float) {
            return CtField.Initializer.constant((Float) value);
        } else if (value instanceof Double) {
            return CtField.Initializer.constant((Double) value);
        }
        return CtField.Initializer.constant((String) value);
    }

    /**
     * @return true if the bits of the primitive value are zero
     */
    private static boolean isZero(Object value) {
        if (value instanceof Integer || value instanceof Long) {
            return ((Number) value).longValue() == 0;
        } else if (value instanceof Float) {
            return Float.floatToRawIntBits((Float) value) == 0;
        } else if (value instanceof Double) {
            return Double.doubleToRawLongBits((Double) value) == 0;
        }
        return false;
    }

    private static boolean isDeclared(CtClass ctClass, String name) {
        try {
            ctClass.getDeclaredField(name);
            return true;
        } catch (NotFoundException e) {
            return false;
        }
    }

    /**
     * @return true if the field was added by this plugin
     */
    static boolean isMarker(CtField field) {
        return (field.getFieldInfo2().getAccessFlags() & AccessFlag.SYNTHETIC) != 0
                && field.getName().startsWith(FIELD_INIT_PREFIX);
    }

    private static boolean isPrimitive(String descriptor) {
        return descriptor.length() == 1;
    }

    private static String markerDescriptor(CtField field) {
        return markerDescriptor(field.getSignature());
    }

    /**
     * @return the descriptor of the static field carrying the initial value of a field, null if not supported
     */
    private static String markerDescriptor(String fieldDescriptor) {
        if (isPrimitive(fieldDescriptor) && "ZBCSIJFD".contains(fieldDescriptor)) {
            return fieldDescriptor;
        }
        if (fieldDescriptor.equals(STRING_DESCRIPTOR)) {
            return STRING_DESCRIPTOR;
        }
        return BOXES.get(fieldDescriptor);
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
