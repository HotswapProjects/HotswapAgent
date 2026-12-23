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
package org.hotswap.agent.util.clinit;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.hotswap.agent.javassist.bytecode.AttributeInfo;
import org.hotswap.agent.javassist.bytecode.BadBytecode;
import org.hotswap.agent.javassist.bytecode.CodeAttribute;
import org.hotswap.agent.javassist.bytecode.CodeIterator;
import org.hotswap.agent.javassist.bytecode.ConstPool;
import org.hotswap.agent.javassist.bytecode.Descriptor;
import org.hotswap.agent.javassist.bytecode.ExceptionTable;
import org.hotswap.agent.javassist.bytecode.LineNumberAttribute;
import org.hotswap.agent.javassist.bytecode.MethodInfo;
import org.hotswap.agent.javassist.bytecode.Opcode;

/**
 * Initializers of instance fields in a constructor, which can be run again on an existing instance.
 * <p>
 * The initializer of a field is the statement <code>this.field = expression;</code> after the call of the super
 * constructor: the code starts with <code>aload_0</code> where the operand stack is empty and ends with
 * <code>putfield</code> of the field. It uses no local variable but <code>this</code>, writes no other instance field,
 * has no exception handler and no jump leaves it or enters it. The expression may call methods, create objects and
 * write static fields, e.g. <code>id = ++counter</code>.
 * <p>
 * Whether the statement runs on every path through the constructor is not checked here.
 */
public final class InstanceInitializer {

    private InstanceInitializer() {
    }

    /**
     * A statement of a constructor: the code in [start, end).
     */
    public static final class Range {
        private final int start;
        private final int end;
        private final byte[] code;

        Range(int start, int end, byte[] code) {
            this.start = start;
            this.end = end;
            this.code = code;
        }

        public int getStart() {
            return start;
        }

        public int getEnd() {
            return end;
        }

        /**
         * @return true if the other statement has the same code
         */
        public boolean isSame(Range other) {
            return Arrays.equals(code, other.code);
        }

        /**
         * @return true if the statement assigns the default value, which the new field has anyway:
         * <code>aload_0; aconst_null/iconst_0/lconst_0/fconst_0/dconst_0; putfield</code>
         */
        public boolean isDefault() {
            if (code.length != 5) {
                return false;
            }
            switch (code[1]) {
                case Opcode.ACONST_NULL:
                case Opcode.ICONST_0:
                case Opcode.LCONST_0:
                case Opcode.FCONST_0:
                case Opcode.DCONST_0:
                    return true;
                default:
                    return false;
            }
        }
    }

    /**
     * @param constructor a constructor of the class which calls the super constructor
     * @param className   name of the class
     * @param fields      instance fields of the class
     * @param assignments the first assignment (position of <code>putfield</code>) of each field in the constructor
     * @return the initializers of the fields by their names, in the order of the code; the fields without an initializer
     * are left out
     */
    public static Map<String, Range> find(MethodInfo constructor, String className, Set<String> fields,
                                          Map<String, Integer> assignments) throws BadBytecode {
        Map<String, Range> initializers = new LinkedHashMap<>();
        CodeAttribute code = constructor.getCodeAttribute();
        if (code == null) {
            return initializers;
        }
        CodeIterator it = code.iterator();
        int superCall = it.skipSuperConstructor();
        if (superCall < 0) {
            return initializers;
        }
        ConstPool cp = constructor.getConstPool();
        List<Integer> instructions = new ArrayList<>();
        Map<Integer, Integer> depths = depths(code, cp, instructions);
        if (depths == null) {
            return initializers;
        }
        List<int[]> jumps = jumps(code, instructions);
        List<Map.Entry<String, Integer>> sorted = new ArrayList<>(assignments.entrySet());
        sorted.sort(Map.Entry.comparingByValue());
        for (Map.Entry<String, Integer> assignment : sorted) {
            String field = assignment.getKey();
            int putfield = assignment.getValue();
            if (!fields.contains(field) || putfield < superCall) {
                continue;
            }
            int start = start(it, instructions, depths, superCall, putfield);
            int end = putfield + 3;
            if (start >= 0 && isInitializer(it, cp, className, instructions, depths, start, putfield)
                    && isSeparate(code, jumps, start, end)) {
                initializers.put(field, new Range(start, end, Arrays.copyOfRange(code.getCode(), start, end)));
            }
        }
        return initializers;
    }

    /**
     * @param statement a statement of the constructor, as found by {@link #find}
     * @param fields    instance fields of the class
     * @return the fields of the class the statement reads (<code>getfield</code>)
     */
    public static Set<String> reads(MethodInfo constructor, Range statement, String className, Set<String> fields)
            throws BadBytecode {
        Set<String> reads = new HashSet<>();
        ConstPool cp = constructor.getConstPool();
        CodeIterator it = constructor.getCodeAttribute().iterator();
        it.move(statement.start);
        while (it.hasNext()) {
            int pc = it.next();
            if (pc >= statement.end) {
                break;
            }
            if (it.byteAt(pc) == Opcode.GETFIELD) {
                int index = it.u16bitAt(pc + 1);
                String name = cp.getFieldrefName(index);
                if (fields.contains(name) && cp.getFieldrefClassName(index).equals(className)) {
                    reads.add(name);
                }
            }
        }
        return reads;
    }

    /**
     * Create a method running the statements of the constructor. The code keeps its positions, the rest of the
     * constructor is replaced with NOPs and a return at its end, so that the jumps and the alignment of switches stay.
     * The line numbers are kept. The stack map has to be rebuilt.
     *
     * @param statements statements of the constructor, as found by {@link #find}
     */
    public static MethodInfo copy(MethodInfo constructor, Collection<Range> statements, String name, int accessFlags) {
        ConstPool cp = constructor.getConstPool();
        CodeAttribute code = constructor.getCodeAttribute();
        byte[] source = code.getCode();
        // NOP is 0
        byte[] bytes = new byte[source.length];
        for (Range statement : statements) {
            System.arraycopy(source, statement.start, bytes, statement.start, statement.end - statement.start);
        }
        // the last instruction of the constructor is return, athrow or goto, which are not in a statement
        bytes[bytes.length - 1] = (byte) Opcode.RETURN;
        CodeAttribute copy = new CodeAttribute(cp, code.getMaxStack(), Math.max(1, code.getMaxLocals()), bytes,
                new ExceptionTable(cp));
        AttributeInfo lines = code.getAttribute(LineNumberAttribute.tag);
        if (lines != null) {
            copy.getAttributes().add(lines.copy(cp, Collections.emptyMap()));
        }
        MethodInfo method = new MethodInfo(cp, name, "()V");
        method.setAccessFlags(accessFlags);
        method.setCodeAttribute(copy);
        return method;
    }

    /**
     * @return depth of the operand stack before each reachable instruction, or null if the code is not understood
     */
    private static Map<Integer, Integer> depths(CodeAttribute code, ConstPool cp, List<Integer> instructions) throws BadBytecode {
        CodeIterator it = code.iterator();
        Map<Integer, Integer> targets = new HashMap<>();
        ExceptionTable handlers = code.getExceptionTable();
        for (int i = 0; i < handlers.size(); i++) {
            targets.put(handlers.handlerPc(i), 1);
        }
        Map<Integer, Integer> depths = new HashMap<>();
        // -1 after an unconditional jump, until a known target
        int depth = 0;
        while (it.hasNext()) {
            int pc = it.next();
            instructions.add(pc);
            Integer target = targets.get(pc);
            if (target != null) {
                if (depth >= 0 && depth != target) {
                    return null;
                }
                depth = target;
            }
            int op = it.byteAt(pc);
            if (op == Opcode.JSR || op == Opcode.JSR_W || op == Opcode.RET
                    || op == Opcode.WIDE && it.byteAt(pc + 1) == Opcode.RET) {
                return null;
            }
            if (depth < 0) {
                continue;
            }
            depths.put(pc, depth);
            depth += StaticInitializer.stackGrow(cp, it, pc, op);
            if (depth < 0) {
                return null;
            }
            for (int jumpTarget : StaticInitializer.targets(it, pc, op)) {
                Integer known = targets.put(jumpTarget, depth);
                if (known != null && known != depth) {
                    return null;
                }
            }
            if (op == Opcode.GOTO || op == Opcode.GOTO_W || op == Opcode.ATHROW || op == Opcode.TABLESWITCH
                    || op == Opcode.LOOKUPSWITCH || op >= Opcode.IRETURN && op <= Opcode.RETURN) {
                depth = -1;
            }
        }
        return depths;
    }

    /**
     * @return {from, target} of all jumps of the code
     */
    private static List<int[]> jumps(CodeAttribute code, List<Integer> instructions) {
        CodeIterator it = code.iterator();
        List<int[]> jumps = new ArrayList<>();
        for (int pc : instructions) {
            for (int target : StaticInitializer.targets(it, pc, it.byteAt(pc))) {
                jumps.add(new int[]{pc, target});
            }
        }
        return jumps;
    }

    /**
     * @return position of the last instruction after the super constructor call and before the assignment, where the
     * operand stack is empty, or -1
     */
    private static int start(CodeIterator it, List<Integer> instructions, Map<Integer, Integer> depths, int superCall,
                             int putfield) {
        int index = Collections.binarySearch(instructions, putfield);
        for (int i = index; i >= 0; i--) {
            int pc = instructions.get(i);
            if (pc <= superCall) {
                return -1;
            }
            Integer depth = depths.get(pc);
            if (depth == null) {
                return -1;
            }
            if (depth == 0) {
                return pc;
            }
        }
        return -1;
    }

    /**
     * @return true if the code from start to the assignment does nothing but compute the value and assign it to this
     */
    private static boolean isInitializer(CodeIterator it, ConstPool cp, String className, List<Integer> instructions,
                                         Map<Integer, Integer> depths, int start, int putfield) {
        if (it.byteAt(start) != Opcode.ALOAD_0
                || !cp.getFieldrefClassName(it.u16bitAt(putfield + 1)).equals(className)) {
            return false;
        }
        int from = Collections.binarySearch(instructions, start);
        int to = Collections.binarySearch(instructions, putfield);
        for (int i = from + 1; i < to; i++) {
            int pc = instructions.get(i);
            int op = it.byteAt(pc);
            Integer depth = depths.get(pc);
            if (depth == null || depth < 1) {
                return false;
            }
            if (StaticInitializer.loadedLocal(it, pc, op) > 0 || StaticInitializer.storedLocal(it, pc, op) >= 0) {
                return false;
            }
            switch (op) {
                case Opcode.PUTFIELD:
                case Opcode.ATHROW:
                case Opcode.MONITORENTER:
                case Opcode.MONITOREXIT:
                    return false;
                // the receiver of the assignment, this at the bottom of the stack, must stay there
                case Opcode.SWAP:
                case Opcode.DUP_X1:
                    if (depth <= 2) {
                        return false;
                    }
                    break;
                case Opcode.DUP_X2:
                case Opcode.DUP2_X1:
                    if (depth <= 3) {
                        return false;
                    }
                    break;
                case Opcode.DUP2_X2:
                    if (depth <= 4) {
                        return false;
                    }
                    break;
                // copy the top, the bottom stays
                case Opcode.DUP:
                case Opcode.DUP2:
                    break;
                default:
                    if (op >= Opcode.IRETURN && op <= Opcode.RETURN) {
                        return false;
                    }
                    // this.peer.field = value; takes this to read peer, the assignment would write peer
                    if (depth - popped(cp, it, pc, op) < 1) {
                        return false;
                    }
                    break;
            }
            for (int target : StaticInitializer.targets(it, pc, op)) {
                if (target <= start || target > putfield) {
                    return false;
                }
            }
        }
        return true;
    }

    /**
     * @return the number of slots the instruction takes from the operand stack, except the dup and swap instructions
     */
    static int popped(ConstPool cp, CodeIterator it, int pc, int op) {
        return pushed(cp, it, pc, op) - StaticInitializer.stackGrow(cp, it, pc, op);
    }

    /**
     * @return the number of slots the instruction pushes to the operand stack, except the dup and swap instructions
     */
    private static int pushed(ConstPool cp, CodeIterator it, int pc, int op) {
        switch (op) {
            case Opcode.LCONST_0:
            case Opcode.LCONST_1:
            case Opcode.DCONST_0:
            case Opcode.DCONST_1:
            case Opcode.LDC2_W:
            case Opcode.LLOAD:
            case Opcode.DLOAD:
            case Opcode.LLOAD_0:
            case Opcode.LLOAD_1:
            case Opcode.LLOAD_2:
            case Opcode.LLOAD_3:
            case Opcode.DLOAD_0:
            case Opcode.DLOAD_1:
            case Opcode.DLOAD_2:
            case Opcode.DLOAD_3:
            case Opcode.LALOAD:
            case Opcode.DALOAD:
            case Opcode.I2L:
            case Opcode.I2D:
            case Opcode.L2D:
            case Opcode.F2L:
            case Opcode.F2D:
            case Opcode.D2L:
                return 2;
            case Opcode.GETSTATIC:
            case Opcode.GETFIELD:
                return Descriptor.dataSize(cp.getFieldrefType(it.u16bitAt(pc + 1)));
            case Opcode.INVOKESTATIC:
            case Opcode.INVOKESPECIAL:
            case Opcode.INVOKEVIRTUAL:
            case Opcode.INVOKEINTERFACE:
                return returnSize(cp.getUtf8Info(cp.getNameAndTypeDescriptor(cp.getMemberNameAndType(it.u16bitAt(pc + 1)))));
            case Opcode.INVOKEDYNAMIC:
                return returnSize(cp.getInvokeDynamicType(it.u16bitAt(pc + 1)));
            case Opcode.WIDE:
                int wideOp = it.byteAt(pc + 1);
                return wideOp >= Opcode.ILOAD && wideOp <= Opcode.ALOAD
                        ? (wideOp == Opcode.LLOAD || wideOp == Opcode.DLOAD ? 2 : 1) : 0;
            default:
                break;
        }
        if (op >= Opcode.ACONST_NULL && op <= Opcode.LDC_W
                || op >= Opcode.ILOAD && op <= Opcode.SALOAD
                || op >= Opcode.I2L && op <= Opcode.DCMPG
                || op == Opcode.NEW || op == Opcode.NEWARRAY || op == Opcode.ANEWARRAY || op == Opcode.ARRAYLENGTH
                || op == Opcode.CHECKCAST || op == Opcode.INSTANCEOF || op == Opcode.MULTIANEWARRAY) {
            return 1;
        }
        if (op >= Opcode.IADD && op <= Opcode.LXOR) {
            // int, long, float, double; the shifts and the bitwise operations of int and long
            return op <= Opcode.DNEG ? ((op - Opcode.IADD) % 2 == 0 ? 1 : 2) : ((op - Opcode.ISHL) % 2 == 0 ? 1 : 2);
        }
        return 0;
    }

    private static int returnSize(String methodDescriptor) {
        return Descriptor.dataSize(methodDescriptor.substring(methodDescriptor.indexOf(')') + 1));
    }

    /**
     * @return true if no jump from outside enters the code in (start, end), a jump to its start is fine, and no
     * exception handler covers a part of it
     */
    private static boolean isSeparate(CodeAttribute code, List<int[]> jumps, int start, int end) {
        for (int[] jump : jumps) {
            boolean inside = jump[0] >= start && jump[0] < end;
            if (!inside && jump[1] > start && jump[1] < end) {
                return false;
            }
        }
        ExceptionTable handlers = code.getExceptionTable();
        for (int i = 0; i < handlers.size(); i++) {
            if (handlers.startPc(i) < end && handlers.endPc(i) > start
                    || handlers.handlerPc(i) >= start && handlers.handlerPc(i) < end) {
                return false;
            }
        }
        return true;
    }
}
