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
package org.hotswap.agent.plugin.jvm.classinit;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.PrintStream;
import java.lang.instrument.ClassDefinition;
import java.lang.instrument.ClassFileTransformer;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.ProtectionDomain;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import javax.tools.JavaCompiler;
import javax.tools.ToolProvider;

import org.hotswap.agent.config.PluginManager;
import org.hotswap.agent.logging.AgentLogger;
import org.hotswap.agent.plugin.jvm.ClassInitPlugin;
import org.hotswap.agent.plugin.jvm.InstanceInitCommand;
import org.hotswap.agent.util.test.WaitHelper;

/**
 * An application with its own class loader and hotswap-agent.properties. Its classes are compiled from the source by
 * javac of the running JDK, so they have the class file version of it.
 */
class App implements AutoCloseable {

    private static final ByteArrayOutputStream LOG = new ByteArrayOutputStream();

    private final Path directory;
    private final URLClassLoader classLoader;

    /**
     * @param mode   value of classInit.staticFields or null if it is not set
     * @param source source of the first version of the classes
     */
    App(String mode, String... source) throws Exception {
        AgentAttacher.attach();
        directory = Files.createTempDirectory("classinit");
        Path classes = directory.resolve("classes");
        Files.createDirectory(classes);
        write(classes.resolve("hotswap-agent.properties"), mode != null ? "classInit.staticFields=" + mode : "");
        compile(classes, source);
        classLoader = new URLClassLoader(new URL[]{classes.toUri().toURL()}, getClass().getClassLoader());
        AgentLogger.getHandler().setPrintStream(new PrintStream(LOG, true));
        log();
    }

    /**
     * Initialize the class.
     */
    Class<?> load(String className) throws Exception {
        return Class.forName(className, true, classLoader);
    }

    /**
     * Redefine the classes by HotswapAgent.
     */
    void hotswap(String... source) throws Exception {
        final Map<Class<?>, byte[]> definitions = definitions(source);
        redefine(() -> PluginManager.getInstance().hotswap(definitions));
    }

    /**
     * Redefine the classes like a debugger does: HotswapAgent is not told whether it succeeded.
     */
    void debuggerHotswap(String... source) throws Exception {
        final Map<Class<?>, byte[]> definitions = definitions(source);
        redefine(() -> {
            List<ClassDefinition> list = new ArrayList<>();
            for (Map.Entry<Class<?>, byte[]> entry : definitions.entrySet()) {
                list.add(new ClassDefinition(entry.getKey(), entry.getValue()));
            }
            PluginManager.getInstance().getInstrumentation().redefineClasses(list.toArray(new ClassDefinition[0]));
        });
    }

    interface Redefinition {
        void run() throws Exception;
    }

    private void redefine(Redefinition redefinition) throws Exception {
        ClassInitPlugin.reloadFlag = true;
        redefinition.run();
        assertTrue("reloadFlag is not reset", waitForReload());
    }

    /**
     * @param redefinition is rejected by the JVM, before or after it calls the transformers
     */
    void rejected(String className, Redefinition redefinition) throws Exception {
        final AtomicBoolean transformed = new AtomicBoolean();
        ClassFileTransformer transformer = new ClassFileTransformer() {
            @Override
            public byte[] transform(ClassLoader loader, String name, Class<?> clazz, ProtectionDomain domain, byte[] bytes) {
                if (loader == classLoader && className.equals(name)) {
                    transformed.set(true);
                }
                return null;
            }
        };
        boolean pending;
        synchronized (ClassInitPlugin.class) {
            pending = ClassInitPlugin.reloadFlag;
            ClassInitPlugin.reloadFlag = true;
        }
        PluginManager.getInstance().getInstrumentation().addTransformer(transformer);
        try {
            redefinition.run();
        } catch (IllegalStateException | UnsupportedOperationException | LinkageError | InternalError expected) {
            // hotswap() wraps exceptions, but not errors, e.g. VerifyError
            if (transformed.get()) {
                // JBR does not report the end of a rejected redefinition, the scheduler would wait 10s for it
                PluginManager.getInstance().getScheduler().onClassesRedefined();
                assertTrue("reloadFlag is not reset", waitForReload());
            } else {
                // nothing was scheduled, but a command of an earlier redefinition may still wait: keep its flag,
                // unless the flag was computed again meanwhile
                synchronized (ClassInitPlugin.class) {
                    if (ClassInitPlugin.reloadFlag) {
                        ClassInitPlugin.reloadFlag = pending;
                    }
                }
            }
            return;
        } finally {
            PluginManager.getInstance().getInstrumentation().removeTransformer(transformer);
        }
        throw new AssertionError("the redefinition should be rejected");
    }

    /**
     * Wait until the scheduled commands of ClassInitPlugin and the initialization of instances have run.
     */
    boolean waitForReload() {
        return WaitHelper.waitForCommand(new WaitHelper.Command() {
            @Override
            public boolean result() {
                return !ClassInitPlugin.reloadFlag && !InstanceInitCommand.isPending();
            }
        }, 15000);
    }

    /**
     * Write the compiled classes to the class directory and return the ones which were there already.
     */
    Map<Class<?>, byte[]> definitions(String... source) throws Exception {
        Path output = Files.createTempDirectory(directory, "new");
        compile(output, source);
        Map<Class<?>, byte[]> definitions = new HashMap<>();
        for (File file : output.toFile().listFiles()) {
            String name = file.getName();
            Path target = directory.resolve("classes").resolve(name);
            boolean added = !target.toFile().exists();
            Files.copy(file.toPath(), target, StandardCopyOption.REPLACE_EXISTING);
            if (!added) {
                definitions.put(classLoader.loadClass(name.substring(0, name.length() - 6)), Files.readAllBytes(file.toPath()));
            }
        }
        return definitions;
    }

    /**
     * @return what ClassInitPlugin logged at the default level since the last call
     */
    List<String> log() {
        String log;
        synchronized (LOG) {
            log = LOG.toString();
            LOG.reset();
        }
        return Arrays.stream(log.split("\n"))
                .filter(line -> line.contains(ClassInitPlugin.class.getName()))
                .map(line -> line.substring(line.indexOf(" - ") + 3))
                .collect(Collectors.toList());
    }

    Object get(String className, String field) throws Exception {
        Field f = load(className).getDeclaredField(field);
        f.setAccessible(true);
        return f.get(null);
    }

    static Object getField(Object instance, String field) throws Exception {
        Field f = instance.getClass().getDeclaredField(field);
        f.setAccessible(true);
        return f.get(instance);
    }

    void set(String className, String field, Object value) throws Exception {
        Field f = load(className).getDeclaredField(field);
        f.setAccessible(true);
        f.set(null, value);
    }

    Object call(String className, String method) throws Exception {
        Method m = load(className).getDeclaredMethod(method);
        m.setAccessible(true);
        return m.invoke(null);
    }

    private static void compile(Path output, String... source) throws Exception {
        JavaCompiler compiler = ToolProvider.getSystemJavaCompiler();
        assertNotNull("JDK is needed", compiler);
        Path sourceFile = Files.createTempDirectory(output.getParent(), "src").resolve("Source.java");
        write(sourceFile, "import java.util.*; import java.util.function.*; " + String.join("\n", source));
        ByteArrayOutputStream errors = new ByteArrayOutputStream();
        int result = compiler.run(null, null, errors, "-g", "-nowarn", "-proc:none", "-cp", output.resolveSibling("classes").toString(), "-d", output.toString(), sourceFile.toString());
        assertFalse(errors.toString(), result != 0);
    }

    private static void write(Path file, String text) throws Exception {
        Files.write(file, text.getBytes(StandardCharsets.UTF_8));
    }

    @Override
    public void close() throws Exception {
        classLoader.close();
        List<Path> files;
        try (Stream<Path> walk = Files.walk(directory)) {
            files = walk.collect(Collectors.toList());
        }
        for (int i = files.size() - 1; i >= 0; i--) {
            Files.delete(files.get(i));
        }
    }
}
