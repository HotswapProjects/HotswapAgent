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

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.regex.Pattern;

import org.hotswap.agent.javassist.bytecode.AccessFlag;
import org.hotswap.agent.javassist.bytecode.BadBytecode;
import org.hotswap.agent.javassist.bytecode.BootstrapMethodsAttribute;
import org.hotswap.agent.javassist.bytecode.ClassFile;
import org.hotswap.agent.javassist.bytecode.CodeAttribute;
import org.hotswap.agent.javassist.bytecode.CodeIterator;
import org.hotswap.agent.javassist.bytecode.ConstPool;
import org.hotswap.agent.javassist.bytecode.Descriptor;
import org.hotswap.agent.javassist.bytecode.ExceptionTable;
import org.hotswap.agent.javassist.bytecode.FieldInfo;
import org.hotswap.agent.javassist.bytecode.MethodInfo;
import org.hotswap.agent.javassist.bytecode.Mnemonic;
import org.hotswap.agent.javassist.bytecode.Opcode;

/**
 * Code of a static initializer (&lt;clinit&gt;) divided into the initializers of static fields and the rest.
 * <p>
 * The code is cut at the places where the operand stack is empty and which no jump and no exception handler crosses,
 * i.e. between statements. A statement is the initializer of a field if it does nothing but evaluate an expression and
 * store it to the field as its last instruction: it writes no other field, uses no local variable and has no exception
 * handler; jumps are allowed within the expression only (the conditional operator, &amp;&amp;, ||). Anything else is the
 * rest: side effects, loops, conditional assignments, values passed through local variables, a = b = value. When a field
 * is written by the rest, its other initializers belong to the rest as well. Statements connected by a local variable
 * are kept together.
 * <p>
 * The code is compared normalized: constant pool items are resolved, jumps are relative, lambda bodies and other
 * synthetic methods of the class are compared by their body instead of their name, numbers of anonymous classes are left
 * out (the bodies of these classes are redefined on their own).
 */
public final class StaticInitializer {

    /**
     * A part of the rest - code which is not the initializer of a single field.
     */
    static final class Rest {
        final Digest digest;
        // own fields the code reads or writes, sorted
        final Set<String> fields;
        // the code can reach also the fields which are not in it, e.g. by a method of the class
        final boolean reachesClass;

        private Rest(Digest digest, Set<String> fields, boolean reachesClass) {
            this.digest = digest;
            this.fields = fields;
            this.reachesClass = reachesClass;
        }
    }

    /**
     * The first 128 bits of SHA-256 of a piece of the code, which are enough.
     */
    static final class Digest {
        private final long high;
        private final long low;

        private Digest(byte[] sha256) {
            long h = 0;
            long l = 0;
            for (int i = 0; i < 8; i++) {
                h = h << 8 | sha256[i] & 0xFF;
                l = l << 8 | sha256[i + 8] & 0xFF;
            }
            this.high = h;
            this.low = l;
        }

        @Override
        public boolean equals(Object o) {
            if (this == o) {
                return true;
            }
            if (!(o instanceof Digest)) {
                return false;
            }
            Digest other = (Digest) o;
            return high == other.high && low == other.low;
        }

        @Override
        public int hashCode() {
            return (int) (high ^ high >>> 32);
        }

        @Override
        public String toString() {
            return String.format("%016x%016x", high, low);
        }
    }

    /**
     * What is needed to compare two versions of the code.
     */
    public static final class Snapshot {

        /**
         * A class without the code.
         */
        public static final Snapshot EMPTY = new Snapshot(Collections.<String, Digest>emptyMap(),
                Collections.<Rest>emptyList(), Collections.<String>emptySet());

        // field -> digest of its initializer
        final Map<String, Digest> initializers;
        final List<Rest> rest;
        // enum constants, only in an enum
        final Set<String> enumConstants;

        private Snapshot(Map<String, Digest> initializers, List<Rest> rest, Set<String> enumConstants) {
            this.initializers = initializers;
            this.rest = rest;
            this.enumConstants = enumConstants;
        }

        public Set<String> getEnumConstants() {
            return enumConstants;
        }

        private List<Digest> restDigests() {
            List<Digest> digests = new ArrayList<>();
            for (Rest part : rest) {
                digests.add(part.digest);
            }
            return digests;
        }

        /**
         * @return true if the code does the same
         */
        public boolean isSame(Snapshot other) {
            return other != null && initializers.equals(other.initializers) && restDigests().equals(other.restDigests());
        }
    }

    /**
     * A statement of the code.
     */
    public static final class Statement {
        final int start;
        final int end;
        // the field this is an initializer of, or null for the rest
        private String field;
        // statements of the rest with the same number are connected by a local variable
        private int group;
        private final Set<String> written = new TreeSet<>();
        private final Set<String> read = new TreeSet<>();
        private boolean reachesClass;
        private String text;

        private Statement(int start, int end) {
            this.start = start;
            this.end = end;
        }

        /**
         * @return the field this is an initializer of, or null for the rest
         */
        public String getField() {
            return field;
        }

        /**
         * @return number of the part of the rest the statement belongs to
         */
        public int getGroup() {
            return group;
        }

        public Set<String> getWrittenFields() {
            return written;
        }

        public Set<String> getReadFields() {
            return read;
        }

        public boolean isReachingClass() {
            return reachesClass;
        }
    }

    // got at the start of the agent, see RedefinedClassRegistry
    private static final MessageDigest SHA_256 = newSha256();

    private final ClassFile classFile;
    private final ConstPool constPool;
    private final String className;
    private final boolean isEnum;
    private final Pattern anonymousClass;
    private final List<Statement> statements = new ArrayList<>();
    // computed once: asked for every statement of an enum
    private Set<String> enumConstants;

    private StaticInitializer(ClassFile classFile) {
        this.classFile = classFile;
        this.constPool = classFile.getConstPool();
        this.className = classFile.getName();
        this.isEnum = (classFile.getAccessFlags() & AccessFlag.ENUM) != 0;
        this.anonymousClass = Pattern.compile("(" + Pattern.quote(className) + "|"
                + Pattern.quote(Descriptor.toJvmName(className)) + ")\\$\\d+");
    }

    /**
     * @param classFile the class
     * @param method    the static initializer of the class or its copy
     */
    public static StaticInitializer parse(ClassFile classFile, MethodInfo method) throws BadBytecode {
        StaticInitializer initializer = new StaticInitializer(classFile);
        CodeAttribute code = method != null ? method.getCodeAttribute() : null;
        if (code != null) {
            initializer.divide(code);
        }
        return initializer;
    }

    /**
     * @return the digests of the code
     */
    public static Snapshot snapshot(ClassFile classFile) throws BadBytecode {
        MethodInfo method = classFile.getStaticInitializer();
        return method != null ? parse(classFile, method).snapshot() : Snapshot.EMPTY;
    }

    public List<Statement> getStatements() {
        return statements;
    }

    /**
     * @return true if the code has an initializer of the field
     */
    public boolean isInitializerOf(String field) {
        for (Statement statement : statements) {
            if (field.equals(statement.field)) {
                return true;
            }
        }
        return false;
    }

    /**
     * @return other fields, the initializers of which read one of the fields
     */
    public Set<String> getReaders(Set<String> fields) {
        Set<String> readers = new TreeSet<>();
        for (Statement statement : statements) {
            if (statement.field != null && !fields.contains(statement.field) && !Collections.disjoint(statement.read, fields)) {
                readers.add(statement.field);
            }
        }
        return readers;
    }

    /**
     * Replace the statements of the method with NOPs. The stack map has to be rebuilt then.
     */
    public static void remove(MethodInfo method, Collection<Statement> removed) {
        CodeAttribute code = method.getCodeAttribute();
        CodeIterator it = code.iterator();
        ExceptionTable handlers = code.getExceptionTable();
        for (Statement statement : removed) {
            for (int i = statement.start; i < statement.end; i++) {
                it.writeByte(Opcode.NOP, i);
            }
            if (statement.end == code.getCodeLength()) {
                it.writeByte(Opcode.RETURN, statement.end - 1);
            }
            for (int i = handlers.size() - 1; i >= 0; i--) {
                if (handlers.startPc(i) >= statement.start && handlers.startPc(i) < statement.end) {
                    handlers.remove(i);
                }
            }
        }
    }

    /**
     * @return true if the field is an enum constant or the array of them
     */
    public boolean isEnumField(String field) {
        return isEnum && (isEnumValues(field) || enumConstants().contains(field));
    }

    /**
     * In javac its name is $VALUES, in eclipse compiler ENUM$VALUES
     */
    private static boolean isEnumValues(String field) {
        return field.startsWith("$VALUES") || field.startsWith("ENUM$VALUES");
    }

    private Set<String> enumConstants() {
        if (enumConstants == null) {
            if (!isEnum) {
                enumConstants = Collections.emptySet();
            } else {
                Set<String> constants = new HashSet<>();
                for (FieldInfo field : classFile.getFields()) {
                    if ((field.getAccessFlags() & AccessFlag.ENUM) != 0) {
                        constants.add(field.getName());
                    }
                }
                enumConstants = constants;
            }
        }
        return enumConstants;
    }

    private Snapshot snapshot() {
        Map<String, StringBuilder> initializers = new LinkedHashMap<>();
        Map<Integer, List<Statement>> groups = new LinkedHashMap<>();
        for (Statement statement : statements) {
            if (statement.field == null) {
                groups.computeIfAbsent(statement.group, k -> new ArrayList<>()).add(statement);
            } else if (!isEnum || !isEnumValues(statement.field)) {
                initializers.computeIfAbsent(statement.field, k -> new StringBuilder()).append(statement.text);
            }
        }
        // the names are kept for the life of the class: interned, they are shared with the other snapshots of the class
        // and with the names of reflected fields
        Map<String, Digest> digests = new HashMap<>();
        for (Map.Entry<String, StringBuilder> entry : initializers.entrySet()) {
            digests.put(entry.getKey().intern(), digest(entry.getValue().toString()));
        }
        List<Rest> rest = new ArrayList<>();
        for (List<Statement> group : groups.values()) {
            StringBuilder text = new StringBuilder();
            Set<String> fields = new TreeSet<>();
            boolean reachesClass = false;
            for (Statement statement : group) {
                text.append(statement.text);
                addInterned(fields, statement.read);
                addInterned(fields, statement.written);
                reachesClass |= statement.reachesClass;
            }
            rest.add(new Rest(digest(text.toString()), fields, reachesClass));
        }
        Set<String> enumConstants = enumConstants();
        if (!enumConstants.isEmpty()) {
            Set<String> interned = new HashSet<>();
            addInterned(interned, enumConstants);
            enumConstants = interned;
        }
        return new Snapshot(digests, rest, enumConstants);
    }

    private static void addInterned(Set<String> target, Set<String> names) {
        for (String name : names) {
            target.add(name.intern());
        }
    }

    // ---------------------------------------- division to statements ----------------------------------------

    private void divide(CodeAttribute code) throws BadBytecode {
        List<Integer> starts = starts(code, new ArrayList<Integer>());
        if (starts == null) {
            starts = Collections.singletonList(0); // not understood, all of it is the rest
        }
        int length = code.getCodeLength();
        for (int i = 0; i < starts.size(); i++) {
            int start = starts.get(i);
            int end = i + 1 < starts.size() ? starts.get(i + 1) : length;
            if (starts.size() > 1 || length > 1) {
                if (start == length - 1 && code.iterator().byteAt(start) == Opcode.RETURN) {
                    continue; // the end of the method
                }
                statements.add(new Statement(start, end));
            }
        }
        Map<Integer, Integer> lastStore = new HashMap<>();
        int group = 0;
        for (Statement statement : statements) {
            statement.group = group++;
            analyze(code, statement, lastStore);
        }
        // a field written also by the rest is not initialized only by its initializers
        Set<String> writtenByRest = new HashSet<>();
        for (Statement statement : statements) {
            if (statement.field == null) {
                writtenByRest.addAll(statement.written);
            }
        }
        for (Statement statement : statements) {
            if (writtenByRest.contains(statement.field)) {
                statement.field = null;
            }
        }
    }

    /**
     * @return where the statements start or null if it is not understood
     */
    private List<Integer> starts(CodeAttribute code, List<Integer> starts) throws BadBytecode {
        CodeIterator it = code.iterator();
        int length = code.getCodeLength();
        Map<Integer, Integer> depths = new HashMap<>(); // stack depth at the targets of jumps
        List<int[]> uncut = new ArrayList<>(); // {from, to}: no statement starts in (from, to)
        ExceptionTable handlers = code.getExceptionTable();
        for (int i = 0; i < handlers.size(); i++) {
            depths.put(handlers.handlerPc(i), 1);
            int from = Math.min(handlers.startPc(i), handlers.handlerPc(i));
            int to = Math.max(handlers.endPc(i), handlers.handlerPc(i) + 1);
            uncut.add(new int[]{from, to});
        }

        List<Integer> candidates = new ArrayList<>();
        int depth = 0;
        boolean reachable = true;
        it.begin();
        while (it.hasNext()) {
            int pc = it.next();
            Integer jumpDepth = depths.get(pc);
            if (jumpDepth != null) {
                depth = jumpDepth;
            } else if (!reachable) {
                return null;
            }
            reachable = true;
            if (depth == 0) {
                candidates.add(pc);
            }
            int op = it.byteAt(pc);
            if (op == Opcode.JSR || op == Opcode.JSR_W || op == Opcode.RET
                    || op == Opcode.WIDE && it.byteAt(pc + 1) == Opcode.RET) {
                return null;
            }
            if (op == Opcode.RETURN && pc != length - 1) {
                return null;
            }
            depth += stackGrow(it, pc, op);
            if (depth < 0) {
                return null;
            }
            for (int target : targets(it, pc, op)) {
                Integer known = depths.put(target, depth);
                if (known != null && known != depth) {
                    return null;
                }
                uncut.add(target > pc ? new int[]{pc, target} : new int[]{target, pc + 1});
            }
            if (op == Opcode.GOTO || op == Opcode.GOTO_W || op == Opcode.ATHROW || op == Opcode.TABLESWITCH
                    || op == Opcode.LOOKUPSWITCH || op == Opcode.RETURN) {
                reachable = false;
            }
        }
        if (it.byteAt(length - 1) != Opcode.RETURN) {
            return null;
        }
        boolean[] inside = new boolean[length + 1];
        for (int[] range : uncut) {
            Arrays.fill(inside, Math.min(range[0] + 1, range[1]), range[1], true);
        }
        for (int candidate : candidates) {
            if (!inside[candidate]) {
                starts.add(candidate);
            }
        }
        return starts;
    }

    private void analyze(CodeAttribute code, Statement statement, Map<Integer, Integer> lastStore) throws BadBytecode {
        CodeIterator it = code.iterator();
        List<Integer> instructions = new ArrayList<>();
        for (it.move(statement.start); it.hasNext() && it.lookAhead() < statement.end; ) {
            instructions.add(it.next());
        }

        int lastPc = instructions.get(instructions.size() - 1);
        boolean initializer = it.byteAt(lastPc) == Opcode.PUTSTATIC && isOwn(constPool.getFieldrefClassName(it.u16bitAt(lastPc + 1)));
        int writes = 0;
        Set<Integer> loaded = new LinkedHashSet<>();
        Set<Integer> stored = new LinkedHashSet<>();
        for (int pc : instructions) {
            int op = it.byteAt(pc);
            int load = loadedLocal(it, pc, op);
            int store = storedLocal(it, pc, op);
            if (load >= 0) {
                loaded.add(load);
            }
            if (store >= 0) {
                stored.add(store);
            }
            initializer &= load < 0 && store < 0;
            switch (op) {
                case Opcode.PUTSTATIC:
                case Opcode.GETSTATIC:
                    writes += op == Opcode.PUTSTATIC ? 1 : 0;
                    int index = it.u16bitAt(pc + 1);
                    if (isOwn(constPool.getFieldrefClassName(index))) {
                        (op == Opcode.PUTSTATIC ? statement.written : statement.read).add(constPool.getFieldrefName(index));
                    } else if (op == Opcode.PUTSTATIC || isInsideOwn(constPool.getFieldrefClassName(index))) {
                        statement.reachesClass = true;
                    }
                    break;
                case Opcode.INVOKESTATIC:
                case Opcode.INVOKESPECIAL:
                case Opcode.INVOKEVIRTUAL:
                case Opcode.INVOKEINTERFACE:
                    statement.reachesClass |= isInsideOwn(memberClass(it.u16bitAt(pc + 1)));
                    break;
                case Opcode.INVOKEDYNAMIC:
                    statement.reachesClass |= text(it, code, instructions, pc, new HashSet<String>())
                            .contains(Descriptor.toJvmName(className) + "#");
                    break;
                case Opcode.LDC:
                case Opcode.LDC_W:
                    int constant = op == Opcode.LDC ? it.byteAt(pc + 1) : it.u16bitAt(pc + 1);
                    int tag = constPool.getTag(constant);
                    statement.reachesClass |= tag == ConstPool.CONST_Class && isInsideOwn(constPool.getClassInfo(constant))
                            || tag == ConstPool.CONST_MethodHandle || tag == ConstPool.CONST_Dynamic;
                    break;
                case Opcode.PUTFIELD:
                case Opcode.MONITORENTER:
                case Opcode.MONITOREXIT:
                    initializer = false;
                    break;
                default:
                    break;
            }
            for (int target : targets(it, pc, op)) {
                // out of the expression
                initializer &= target > pc && target <= lastPc;
            }
        }
        ExceptionTable handlers = code.getExceptionTable();
        for (int i = 0; i < handlers.size(); i++) {
            initializer &= handlers.startPc(i) >= statement.end || handlers.endPc(i) <= statement.start;
        }
        if (initializer && writes == 1) {
            statement.field = constPool.getFieldrefName(it.u16bitAt(lastPc + 1));
        }

        for (int local : loaded) {
            Integer group = lastStore.get(local);
            if (group != null && group != statement.group) {
                // join the groups
                for (Statement other : statements) {
                    if (other.group == statement.group && other != statement) {
                        other.group = group;
                    }
                }
                int joined = statement.group;
                statement.group = group;
                for (Map.Entry<Integer, Integer> entry : lastStore.entrySet()) {
                    if (entry.getValue() == joined) {
                        entry.setValue(group);
                    }
                }
            }
        }
        for (int local : stored) {
            lastStore.put(local, statement.group);
        }

        StringBuilder text = new StringBuilder();
        for (int i = 0; i < instructions.size(); i++) {
            // the ordinal, 'new, dup, ldc name, push ordinal', changes whenever the constants before it do
            if (i != 3 || !isEnum || statement.field == null || !enumConstants().contains(statement.field)
                    || it.byteAt(instructions.get(0)) != Opcode.NEW) {
                text.append(text(it, code, instructions, instructions.get(i), new HashSet<String>())).append('\n');
            }
        }
        appendHandlers(text, code, instructions);
        statement.text = text.toString();
    }

    private boolean isOwn(String name) {
        return className.equals(name);
    }

    private boolean isInsideOwn(String name) {
        return isOwn(name) || name.startsWith(className + "$");
    }

    // ---------------------------------------- instructions ----------------------------------------

    private int stackGrow(CodeIterator it, int pc, int op) {
        return stackGrow(constPool, it, pc, op);
    }

    /**
     * @return the change of the depth of the operand stack by the instruction, in slots
     */
    static int stackGrow(ConstPool constPool, CodeIterator it, int pc, int op) {
        int index;
        String desc;
        switch (op) {
            case Opcode.GETSTATIC:
                return Descriptor.dataSize(constPool.getFieldrefType(it.u16bitAt(pc + 1)));
            case Opcode.PUTSTATIC:
                return -Descriptor.dataSize(constPool.getFieldrefType(it.u16bitAt(pc + 1)));
            case Opcode.GETFIELD:
                return Descriptor.dataSize(constPool.getFieldrefType(it.u16bitAt(pc + 1))) - 1;
            case Opcode.PUTFIELD:
                return -Descriptor.dataSize(constPool.getFieldrefType(it.u16bitAt(pc + 1))) - 1;
            case Opcode.INVOKESTATIC:
            case Opcode.INVOKESPECIAL:
            case Opcode.INVOKEVIRTUAL:
            case Opcode.INVOKEINTERFACE:
                index = it.u16bitAt(pc + 1);
                desc = constPool.getUtf8Info(constPool.getNameAndTypeDescriptor(constPool.getMemberNameAndType(index)));
                return Descriptor.dataSize(desc) - (op == Opcode.INVOKESTATIC ? 0 : 1);
            case Opcode.INVOKEDYNAMIC:
                return Descriptor.dataSize(constPool.getInvokeDynamicType(it.u16bitAt(pc + 1)));
            case Opcode.MULTIANEWARRAY:
                return 1 - it.byteAt(pc + 3);
            case Opcode.WIDE:
                return Opcode.STACK_GROW[it.byteAt(pc + 1)];
            default:
                return Opcode.STACK_GROW[op];
        }
    }

    static List<Integer> targets(CodeIterator it, int pc, int op) {
        if (op >= Opcode.IFEQ && op <= Opcode.GOTO || op == Opcode.IFNULL || op == Opcode.IFNONNULL) {
            return Collections.singletonList(pc + it.s16bitAt(pc + 1));
        }
        if (op == Opcode.GOTO_W) {
            return Collections.singletonList(pc + it.s32bitAt(pc + 1));
        }
        if (op != Opcode.TABLESWITCH && op != Opcode.LOOKUPSWITCH) {
            return Collections.emptyList();
        }
        List<Integer> targets = new ArrayList<>();
        int base = (pc & ~3) + 4;
        targets.add(pc + it.s32bitAt(base));
        if (op == Opcode.TABLESWITCH) {
            int count = it.s32bitAt(base + 8) - it.s32bitAt(base + 4) + 1;
            for (int i = 0; i < count; i++) {
                targets.add(pc + it.s32bitAt(base + 12 + 4 * i));
            }
        } else {
            int count = it.s32bitAt(base + 4);
            for (int i = 0; i < count; i++) {
                targets.add(pc + it.s32bitAt(base + 12 + 8 * i));
            }
        }
        return targets;
    }

    static int loadedLocal(CodeIterator it, int pc, int op) {
        if (op == Opcode.WIDE) {
            int wideOp = it.byteAt(pc + 1);
            return wideOp >= Opcode.ILOAD && wideOp <= Opcode.ALOAD || wideOp == Opcode.IINC ? it.u16bitAt(pc + 2) : -1;
        }
        if (op >= Opcode.ILOAD && op <= Opcode.ALOAD || op == Opcode.IINC) {
            return it.byteAt(pc + 1);
        }
        return op >= Opcode.ILOAD_0 && op <= Opcode.ALOAD_3 ? (op - Opcode.ILOAD_0) % 4 : -1;
    }

    static int storedLocal(CodeIterator it, int pc, int op) {
        if (op == Opcode.WIDE) {
            int wideOp = it.byteAt(pc + 1);
            return wideOp >= Opcode.ISTORE && wideOp <= Opcode.ASTORE || wideOp == Opcode.IINC ? it.u16bitAt(pc + 2) : -1;
        }
        if (op >= Opcode.ISTORE && op <= Opcode.ASTORE || op == Opcode.IINC) {
            return it.byteAt(pc + 1);
        }
        return op >= Opcode.ISTORE_0 && op <= Opcode.ASTORE_3 ? (op - Opcode.ISTORE_0) % 4 : -1;
    }

    // ---------------------------------------- normalized text ----------------------------------------

    private String text(CodeIterator it, CodeAttribute code, List<Integer> instructions, int pc,
                        Set<String> visited) throws BadBytecode {
        int op = it.byteAt(pc);
        switch (op) {
            case Opcode.LDC:
                return "ldc " + constant(it.byteAt(pc + 1), visited);
            case Opcode.LDC_W:
            case Opcode.LDC2_W:
                return "ldc " + constant(it.u16bitAt(pc + 1), visited);
            case Opcode.GETSTATIC:
            case Opcode.PUTSTATIC:
            case Opcode.GETFIELD:
            case Opcode.PUTFIELD:
            case Opcode.INVOKESTATIC:
            case Opcode.INVOKESPECIAL:
            case Opcode.INVOKEVIRTUAL:
            case Opcode.INVOKEINTERFACE:
            case Opcode.NEW:
            case Opcode.ANEWARRAY:
            case Opcode.CHECKCAST:
            case Opcode.INSTANCEOF:
            case Opcode.INVOKEDYNAMIC:
                return Mnemonic.OPCODE[op] + " " + constant(it.u16bitAt(pc + 1), visited);
            case Opcode.MULTIANEWARRAY:
                return Mnemonic.OPCODE[op] + " " + constant(it.u16bitAt(pc + 1), visited) + " " + it.byteAt(pc + 3);
            default:
                break;
        }
        List<Integer> targets = targets(it, pc, op);
        StringBuilder text = new StringBuilder(op == Opcode.GOTO_W ? "goto" : Mnemonic.OPCODE[op]);
        if (!targets.isEmpty()) {
            for (int target : targets) {
                // a target just after the last instruction has no index, it is the negative insertion point
                text.append(' ').append(Collections.binarySearch(instructions, target) - Collections.binarySearch(instructions, pc));
            }
            int base = (pc & ~3) + 4;
            if (op == Opcode.TABLESWITCH) {
                text.append(" low ").append(it.s32bitAt(base + 4));
            } else if (op == Opcode.LOOKUPSWITCH) {
                for (int i = 0; i < it.s32bitAt(base + 4); i++) {
                    text.append(" key ").append(it.s32bitAt(base + 8 + 8 * i));
                }
            }
            return text.toString();
        }
        int position = Collections.binarySearch(instructions, pc);
        int end = position + 1 < instructions.size() ? instructions.get(position + 1) : end(code, pc);
        for (int i = pc + 1; i < end; i++) {
            text.append(' ').append(it.byteAt(i));
        }
        return text.toString();
    }

    private static int end(CodeAttribute code, int pc) throws BadBytecode {
        CodeIterator it = code.iterator();
        it.move(pc);
        it.next();
        return it.hasNext() ? it.lookAhead() : code.getCodeLength();
    }

    private String constant(int index, Set<String> visited) throws BadBytecode {
        int tag = constPool.getTag(index);
        switch (tag) {
            case ConstPool.CONST_Class:
                return "class " + normalize(constPool.getClassInfo(index));
            case ConstPool.CONST_String:
                String value = constPool.getStringInfo(index);
                return "string " + value.length() + ":" + value;
            case ConstPool.CONST_Integer:
                return "int " + constPool.getIntegerInfo(index);
            case ConstPool.CONST_Long:
                return "long " + constPool.getLongInfo(index);
            case ConstPool.CONST_Float:
                return "float " + Float.floatToRawIntBits(constPool.getFloatInfo(index));
            case ConstPool.CONST_Double:
                return "double " + Double.doubleToRawLongBits(constPool.getDoubleInfo(index));
            case ConstPool.CONST_Fieldref:
            case ConstPool.CONST_Methodref:
            case ConstPool.CONST_InterfaceMethodref:
                return member(index, visited);
            case ConstPool.CONST_MethodHandle:
                return "handle " + constPool.getMethodHandleKind(index) + " " + member(constPool.getMethodHandleIndex(index), visited);
            case ConstPool.CONST_MethodType:
                return "type " + normalize(constPool.getUtf8Info(constPool.getMethodTypeInfo(index)));
            case ConstPool.CONST_InvokeDynamic:
                return dynamic(constPool.getInvokeDynamicBootstrap(index), constPool.getInvokeDynamicNameAndType(index), visited);
            case ConstPool.CONST_Dynamic:
                return dynamic(constPool.getDynamicBootstrap(index), constPool.getDynamicNameAndType(index), visited);
            default:
                throw new BadBytecode("unexpected constant " + tag);
        }
    }

    private String memberClass(int index) {
        return constPool.getClassInfo(constPool.getMemberClass(index));
    }

    private String member(int index, Set<String> visited) throws BadBytecode {
        int nameAndType = constPool.getMemberNameAndType(index);
        String name = constPool.getUtf8Info(constPool.getNameAndTypeName(nameAndType));
        String desc = constPool.getUtf8Info(constPool.getNameAndTypeDescriptor(nameAndType));
        String owner = memberClass(index);
        if (constPool.getTag(index) != ConstPool.CONST_Fieldref && isOwn(owner)) {
            MethodInfo method = method(name, desc);
            if (method != null && (method.getAccessFlags() & AccessFlag.SYNTHETIC) != 0 && method.getCodeAttribute() != null) {
                // e.g. lambda$static$0, the number changes when a lambda is added before it
                String prefix = Descriptor.toJvmName(className) + "#synthetic " + normalize(desc);
                return visited.add(name + desc) ? prefix + " {" + body(method, visited) + "}" : prefix;
            }
        }
        return Descriptor.toJvmName(normalize(owner)) + "#" + name + " " + normalize(desc);
    }

    private MethodInfo method(String name, String desc) {
        for (MethodInfo method : classFile.getMethods()) {
            if (method.getName().equals(name) && method.getDescriptor().equals(desc)) {
                return method;
            }
        }
        return null;
    }

    private String body(MethodInfo method, Set<String> visited) throws BadBytecode {
        CodeAttribute code = method.getCodeAttribute();
        CodeIterator it = code.iterator();
        List<Integer> instructions = new ArrayList<>();
        while (it.hasNext()) {
            instructions.add(it.next());
        }
        StringBuilder text = new StringBuilder();
        for (int pc : instructions) {
            text.append(text(it, code, instructions, pc, visited)).append('\n');
        }
        appendHandlers(text, code, instructions);
        return text.toString();
    }

    private void appendHandlers(StringBuilder text, CodeAttribute code, List<Integer> instructions) {
        ExceptionTable handlers = code.getExceptionTable();
        for (int i = 0; i < handlers.size(); i++) {
            int start = Collections.binarySearch(instructions, handlers.startPc(i));
            if (start >= 0) {
                int type = handlers.catchType(i);
                text.append("catch ").append(start)
                        .append(' ').append(Collections.binarySearch(instructions, handlers.endPc(i)))
                        .append(' ').append(Collections.binarySearch(instructions, handlers.handlerPc(i)))
                        .append(' ').append(type == 0 ? "any" : normalize(constPool.getClassInfo(type))).append('\n');
            }
        }
    }

    private String dynamic(int bootstrap, int nameAndType, Set<String> visited) throws BadBytecode {
        StringBuilder text = new StringBuilder("dynamic ");
        text.append(constPool.getUtf8Info(constPool.getNameAndTypeName(nameAndType))).append(' ')
                .append(normalize(constPool.getUtf8Info(constPool.getNameAndTypeDescriptor(nameAndType))));
        BootstrapMethodsAttribute attribute = (BootstrapMethodsAttribute) classFile.getAttribute(BootstrapMethodsAttribute.tag);
        BootstrapMethodsAttribute.BootstrapMethod method = attribute.getMethods()[bootstrap];
        text.append(' ').append(constant(method.methodRef, visited));
        for (int argument : method.arguments) {
            text.append(", ").append(constant(argument, visited));
        }
        return text.toString();
    }

    private String normalize(String classOrDescriptor) {
        return classOrDescriptor.indexOf('$') < 0 ? classOrDescriptor
                : anonymousClass.matcher(classOrDescriptor).replaceAll("$1\\$#");
    }

    private static Digest digest(String text) {
        byte[] sha256 = text.getBytes(StandardCharsets.UTF_8);
        synchronized (SHA_256) {
            sha256 = SHA_256.digest(sha256);
        }
        return new Digest(sha256);
    }

    private static MessageDigest newSha256() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    // ---------------------------------------- comparison ----------------------------------------

    /**
     * Difference of two versions of the code.
     */
    public static final class Difference {

        private final Set<String> changed = new TreeSet<>();
        private final Set<String> restart = new TreeSet<>();
        private boolean restChanged;

        /**
         * @return existing fields whose initializer changed and can be run alone
         */
        public Set<String> getChanged() {
            return changed;
        }

        /**
         * @return existing fields which may differ from the ones after restart and cannot be initialized alone
         */
        public Set<String> getRestart() {
            return restart;
        }

        /**
         * @return true if code which is not the initializer of a single field changed
         */
        public boolean isRestChanged() {
            return restChanged;
        }

        private void addRest(Rest part, Set<String> existing) {
            restChanged = true;
            for (String field : part.fields) {
                if (existing.contains(field)) {
                    restart.add(field);
                }
            }
        }

        public boolean isEmpty() {
            return changed.isEmpty() && restart.isEmpty() && !restChanged;
        }
    }

    /**
     * @param before   the previous version
     * @param after    the new version
     * @param existing the fields of the new version which the previous one has as well; a field added is not a difference
     * @param declared all static fields of the new version
     */
    public static Difference compare(Snapshot before, Snapshot after, Set<String> existing, Set<String> declared) {
        Difference difference = new Difference();

        for (Map.Entry<String, Digest> entry : new TreeMap<>(after.initializers).entrySet()) {
            String field = entry.getKey();
            if (existing.contains(field) && !entry.getValue().equals(before.initializers.get(field))) {
                (after.enumConstants.contains(field) ? difference.restart : difference.changed).add(field);
            }
        }
        for (String field : before.initializers.keySet()) {
            // a field, the initializer of which was removed. A field removed or moved to the rest is not here.
            if (existing.contains(field) && !after.initializers.containsKey(field)) {
                difference.restart.add(field);
            }
        }

        Map<Digest, Integer> counts = new HashMap<>();
        for (Rest part : before.rest) {
            counts.merge(part.digest, 1, Integer::sum);
        }
        List<Digest> keptAfter = new ArrayList<>();
        for (Rest part : after.rest) {
            if (counts.merge(part.digest, -1, Integer::sum) >= 0) {
                keptAfter.add(part.digest);
            } else if (!isInitializationOf(part, existing, declared)) {
                difference.addRest(part, existing);
            }
        }
        counts.clear();
        for (Rest part : after.rest) {
            counts.merge(part.digest, 1, Integer::sum);
        }
        List<Digest> keptBefore = new ArrayList<>();
        for (Rest part : before.rest) {
            if (counts.merge(part.digest, -1, Integer::sum) >= 0) {
                keptBefore.add(part.digest);
            } else if (part.reachesClass || part.fields.isEmpty() || !Collections.disjoint(part.fields, declared)) {
                difference.addRest(part, existing);
            }
        }
        // reordered
        difference.restChanged |= !keptAfter.equals(keptBefore);

        if (difference.restChanged) {
            difference.restart.addAll(difference.changed);
            difference.changed.clear();
        } else {
            for (Rest part : after.rest) {
                for (String field : new ArrayList<>(difference.changed)) {
                    // the code may have changed the value of the field
                    if (part.fields.contains(field) || part.reachesClass && !isInitializationOf(part, existing, declared)) {
                        difference.changed.remove(field);
                        difference.restart.add(field);
                    }
                }
            }
        }
        return difference;
    }

    /**
     * @return true if the code touches the added fields only
     */
    private static boolean isInitializationOf(Rest part, Set<String> existing, Set<String> declared) {
        return !part.reachesClass && !part.fields.isEmpty() && declared.containsAll(part.fields)
                && Collections.disjoint(part.fields, existing);
    }
}
