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
import java.util.Arrays;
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
 * every constructor: <code>int count = 10;</code>, <code>String name = "abc";</code>, <code>Integer boxed = 10;</code>,
 * <code>Object o = "abc";</code>, <code>Number n = 10L;</code>, <code>Color color = Color.RED;</code>,
 * <code>Class&lt;?&gt; type = Foo.class;</code>. The constructors themselves are not run.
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
    private static final String OBJECT_DESCRIPTOR = "Ljava/lang/Object;";
    private static final String CLASS_DESCRIPTOR = "Ljava/lang/Class;";
    private static final String NUMBER_DESCRIPTOR = "Ljava/lang/Number;";
    private static final String COMPARABLE_DESCRIPTOR = "Ljava/lang/Comparable;";
    private static final String SERIALIZABLE_DESCRIPTOR = "Ljava/io/Serializable;";
    private static final String CONSTABLE_DESCRIPTOR = "Ljava/lang/constant/Constable;";
    private static final String CONSTANT_DESC_DESCRIPTOR = "Ljava/lang/constant/ConstantDesc;";

    // types of fields JBR gives a String marker value as a String: String and its supertypes
    private static final Set<String> STRING_TYPES = new HashSet<>(Arrays.asList(STRING_DESCRIPTOR, OBJECT_DESCRIPTOR,
            "Ljava/lang/CharSequence;", COMPARABLE_DESCRIPTOR, SERIALIZABLE_DESCRIPTOR, CONSTABLE_DESCRIPTOR,
            CONSTANT_DESC_DESCRIPTOR));

    // box class name -> name of its primitive type, for primitive class literals (int.class is Integer.TYPE)
    private static final Map<String, String> PRIMITIVE_CLASSES = new HashMap<>();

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

        PRIMITIVE_CLASSES.put("java.lang.Boolean", "boolean");
        PRIMITIVE_CLASSES.put("java.lang.Byte", "byte");
        PRIMITIVE_CLASSES.put("java.lang.Character", "char");
        PRIMITIVE_CLASSES.put("java.lang.Short", "short");
        PRIMITIVE_CLASSES.put("java.lang.Integer", "int");
        PRIMITIVE_CLASSES.put("java.lang.Long", "long");
        PRIMITIVE_CLASSES.put("java.lang.Float", "float");
        PRIMITIVE_CLASSES.put("java.lang.Double", "double");
        PRIMITIVE_CLASSES.put("java.lang.Void", "void");
    }

    /**
     * The initial value of a new field: the type and the ConstantValue of its marker field.
     */
    static final class InitialValue {
        // descriptor of the marker field
        final String markerDescriptor;
        // Integer for int, short, byte, char and boolean, Long, Float, Double or String
        final Object constant;

        InitialValue(String markerDescriptor, Object constant) {
            this.markerDescriptor = markerDescriptor;
            this.constant = constant;
        }

        @Override
        public boolean equals(Object o) {
            if (!(o instanceof InitialValue)) {
                return false;
            }
            InitialValue other = (InitialValue) o;
            return markerDescriptor.equals(other.markerDescriptor) && constant.equals(other.constant);
        }

        @Override
        public int hashCode() {
            return markerDescriptor.hashCode() * 31 + constant.hashCode();
        }

        @Override
        public String toString() {
            return markerDescriptor + "=" + constant;
        }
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
     * initialized: primitive or a class type (not an array)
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
     * @param fields names of instance fields of the class
     * @return the value each field is initialized with in all constructors which do not call another constructor of
     * the class, by field name. A field initialized differently is left out.
     */
    static Map<String, InitialValue> initialValues(CtClass ctClass, Set<String> fields) throws CannotCompileException {
        Map<String, InitialValue> values = null;
        for (CtConstructor constructor : ctClass.getDeclaredConstructors()) {
            if (!constructor.callsSuper()) {
                // the fields are initialized by the called constructor
                continue;
            }
            Map<String, InitialValue> constructorValues = initialValues(ctClass, constructor.getMethodInfo2(), fields);
            if (values == null) {
                values = constructorValues;
            } else {
                values.entrySet().retainAll(constructorValues.entrySet());
            }
        }
        return values != null ? values : Collections.<String, InitialValue>emptyMap();
    }

    /**
     * @return the constants the fields are first assigned in the constructor, if the assignment runs on every path to a
     * normal return and no other assignment of the field can run before it
     */
    private static Map<String, InitialValue> initialValues(CtClass ctClass, MethodInfo constructor, Set<String> fields) {
        Map<String, InitialValue> values = new LinkedHashMap<>();
        CodeAttribute code = constructor.getCodeAttribute();
        if (code == null) {
            return values;
        }
        ConstPool cp = constructor.getConstPool();
        // field -> positions of its assignments, in the order of the code
        Map<String, List<Integer>> assignments = new HashMap<>();
        // field -> the constant of the first assignment and the position of its aload_0
        Map<String, InitialValue> candidates = new LinkedHashMap<>();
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
                            InitialValue value = assignedValue(ctClass, it, cp, previous, cp.getFieldrefType(index), start);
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
            for (Map.Entry<String, InitialValue> candidate : candidates.entrySet()) {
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
     * Recognize the value assigned by the instructions before <code>putfield</code>:
     * <ul>
     * <li><code>aload_0; constant</code> - a primitive constant, a String into String or its supertype</li>
     * <li><code>aload_0; constant; Box.valueOf</code> - a box into the box or its supertype</li>
     * <li><code>aload_0; getstatic E.X</code> - an enum constant into a field of the enum type</li>
     * <li><code>aload_0; ldc Foo.class</code> or <code>aload_0; getstatic Integer.TYPE</code> - a class literal</li>
     * </ul>
     * The supported combinations are those JBR recognizes from the type of the field and of its marker.
     *
     * @param start receives the position of aload_0
     * @return the value or null
     */
    private static InitialValue assignedValue(CtClass ctClass, CodeIterator it, ConstPool cp, int[] previous,
                                              String fieldDescriptor, int[] start) {
        if (isPrimitive(fieldDescriptor)) {
            return constantAssignment(it, cp, previous, 0, fieldDescriptor, start);
        }
        int pos = previous[0];
        if (pos < 0) {
            return null;
        }
        switch (it.byteAt(pos)) {
            case Opcode.INVOKESTATIC: {
                String primitive = boxedPrimitive(cp, it.u16bitAt(pos + 1));
                if (primitive == null || !isBoxAssignable(primitive, fieldDescriptor)) {
                    return null;
                }
                return constantAssignment(it, cp, previous, 1, primitive, start);
            }
            case Opcode.GETSTATIC: {
                String value = staticConstant(ctClass, cp, it.u16bitAt(pos + 1), fieldDescriptor);
                return value != null ? referenceAssignment(it, previous, value, start) : null;
            }
            case Opcode.LDC:
            case Opcode.LDC_W: {
                int index = it.byteAt(pos) == Opcode.LDC ? it.byteAt(pos + 1) : it.u16bitAt(pos + 1);
                if (cp.getTag(index) == ConstPool.CONST_Class) {
                    if (!fieldDescriptor.equals(CLASS_DESCRIPTOR)) {
                        return null;
                    }
                    // JBR resolves the internal name, "a/b/C" or "[La/b/C;", by the loader of the class
                    String name = cp.getClassInfoByDescriptor(index);
                    if (name.charAt(0) == 'L') {
                        name = name.substring(1, name.length() - 1);
                    }
                    return referenceAssignment(it, previous, name, start);
                }
                if (STRING_TYPES.contains(fieldDescriptor)) {
                    return constantAssignment(it, cp, previous, 0, STRING_DESCRIPTOR, start);
                }
                return null;
            }
            default:
                return null;
        }
    }

    /**
     * @param i index in previous of the constant instruction, aload_0 is before it
     */
    private static InitialValue constantAssignment(CodeIterator it, ConstPool cp, int[] previous, int i,
                                                   String markerDescriptor, int[] start) {
        int constantPos = previous[i];
        if (constantPos < 0 || previous[i + 1] < 0 || it.byteAt(previous[i + 1]) != Opcode.ALOAD_0) {
            return null;
        }
        Object value = constant(it, cp, constantPos);
        if (value == null || !sameKind(value, markerDescriptor)) {
            return null;
        }
        start[0] = previous[i + 1];
        return new InitialValue(markerDescriptor, value);
    }

    /**
     * An enum constant or a class literal, which JBR finds by the String marker value.
     */
    private static InitialValue referenceAssignment(CodeIterator it, int[] previous, String value, int[] start) {
        if (previous[1] < 0 || it.byteAt(previous[1]) != Opcode.ALOAD_0) {
            return null;
        }
        start[0] = previous[1];
        return new InitialValue(STRING_DESCRIPTOR, value);
    }

    /**
     * @return the descriptor of the primitive type boxed by the method if it is <code>Box.valueOf(primitive)</code>,
     * otherwise null
     */
    private static String boxedPrimitive(ConstPool cp, int index) {
        if (cp.getTag(index) != ConstPool.CONST_Methodref || !cp.getMethodrefName(index).equals("valueOf")) {
            return null;
        }
        String boxDescriptor = "L" + Descriptor.toJvmName(cp.getMethodrefClassName(index)) + ";";
        String primitive = BOXES.get(boxDescriptor);
        if (primitive == null || !cp.getMethodrefType(index).equals("(" + primitive + ")" + boxDescriptor)) {
            return null;
        }
        return primitive;
    }

    /**
     * @return the value of the String marker for <code>getstatic</code> assigned to the field: the name of a primitive
     * type for <code>Integer.TYPE</code> etc. into a Class field, the name of an enum constant into a field of the
     * enum type, otherwise null
     */
    private static String staticConstant(CtClass ctClass, ConstPool cp, int index, String fieldDescriptor) {
        String owner = cp.getFieldrefClassName(index);
        String name = cp.getFieldrefName(index);
        String type = cp.getFieldrefType(index);
        if (fieldDescriptor.equals(CLASS_DESCRIPTOR)) {
            return type.equals(CLASS_DESCRIPTOR) && name.equals("TYPE") ? PRIMITIVE_CLASSES.get(owner) : null;
        }
        if (!type.equals(fieldDescriptor) || !fieldDescriptor.equals("L" + Descriptor.toJvmName(owner) + ";")
                || owner.equals(ctClass.getName())) {
            // An enum assigning its own constant runs during its static initialization, when the constants
            // after the current one are still null.
            return null;
        }
        return isEnumConstant(ctClass, owner, name) ? name : null;
    }

    private static boolean isEnumConstant(CtClass ctClass, String owner, String name) {
        CtClass enumClass = ctClass.getClassPool().getOrNull(owner);
        if (enumClass == null || !enumClass.isEnum()) {
            return false;
        }
        try {
            int flags = enumClass.getDeclaredField(name).getFieldInfo2().getAccessFlags();
            return (flags & AccessFlag.ENUM) != 0 && (flags & AccessFlag.STATIC) != 0;
        } catch (NotFoundException e) {
            return false;
        }
    }

    /**
     * @return true if JBR stores the box of the primitive type into a field of the type, see is_box_assignable_to
     */
    private static boolean isBoxAssignable(String primitive, String fieldDescriptor) {
        if (primitive.equals(BOXES.get(fieldDescriptor))) {
            return true;
        }
        switch (fieldDescriptor) {
            case OBJECT_DESCRIPTOR:
            case COMPARABLE_DESCRIPTOR:
            case SERIALIZABLE_DESCRIPTOR:
            case CONSTABLE_DESCRIPTOR:
                return true;
            case NUMBER_DESCRIPTOR:
                return !primitive.equals("Z") && !primitive.equals("C");
            case CONSTANT_DESC_DESCRIPTOR:
                return "IJFD".contains(primitive);
            default:
                return false;
        }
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
    static void addMarkers(CtClass ctClass, Map<String, InitialValue> values) throws CannotCompileException, NotFoundException {
        for (Map.Entry<String, InitialValue> entry : values.entrySet()) {
            String name = entry.getKey();
            Object value = entry.getValue().constant;
            CtField field = ctClass.getDeclaredField(name);
            String markerDescriptor = entry.getValue().markerDescriptor;
            if (isPrimitive(field.getSignature()) && isZero(value)) {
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

    /**
     * @return true if the field may get an initial value: a primitive or a class type, not an array
     */
    private static boolean canBeInitialized(String fieldDescriptor) {
        return isPrimitive(fieldDescriptor) ? "ZBCSIJFD".contains(fieldDescriptor) : fieldDescriptor.charAt(0) == 'L';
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
