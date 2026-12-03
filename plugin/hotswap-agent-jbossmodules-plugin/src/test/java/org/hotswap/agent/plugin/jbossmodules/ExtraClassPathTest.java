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
package org.hotswap.agent.plugin.jbossmodules;

import org.hotswap.agent.javassist.ClassPool;
import org.hotswap.agent.util.classloader.HotswapAgentClassLoaderExt;
import org.jboss.modules.DependencySpec;
import org.jboss.modules.Module;
import org.jboss.modules.ModuleFinder;
import org.jboss.modules.ModuleLoader;
import org.jboss.modules.ModuleSpec;
import org.jboss.modules.ResourceLoaderSpec;
import org.jboss.modules.ResourceLoaders;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.BufferedReader;
import java.io.File;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.URL;
import java.nio.file.Files;

import static org.junit.Assert.assertEquals;
import static org.junit.Assume.assumeTrue;

/**
 * The extraClasspath of a module class loader.
 */
public class ExtraClassPathTest {

    // not in org.hotswap.agent, the classes of the agent are loaded by the system class loader in every module
    private static final String CLASS_NAME = "extraclasspath.Hello";
    private static final String CLASS_FILE = "extraclasspath/Hello.class";
    private static final String RESOURCE = "hello.txt";

    @Rule
    public TemporaryFolder folder = new TemporaryFolder();

    private File moduleRoot;
    private File extraClassPath;
    private ClassLoader classLoader;

    @Before
    public void before() throws Exception {
        moduleRoot = folder.newFolder("module");
        copyClassFile(moduleRoot);
        // the path of a directory may have a character that a URL escapes
        extraClassPath = folder.newFolder("extra classpath");

        ModuleLoader moduleLoader = new ModuleLoader(new ModuleFinder[]{new ModuleFinder() {
            @Override
            public ModuleSpec findModule(String name, ModuleLoader delegateLoader) {
                return ModuleSpec.build(name)
                        .addResourceRoot(ResourceLoaderSpec.createResourceLoaderSpec(
                                ResourceLoaders.createFileResourceLoader("module", moduleRoot)))
                        .addDependency(DependencySpec.createLocalDependencySpec())
                        .create();
            }
        }});
        classLoader = moduleLoader.loadModule("test").getClassLoader();
    }

    @Test
    public void classIsLoadedFromExtraClassPath() throws Exception {
        copyClassFile(extraClassPath);
        setExtraClassPath();

        assertEquals(extraClassPath.toURI().toURL(), locationOfHello());
    }

    /**
     * A class file that cannot be read must not hide the class of the module (issue #676).
     */
    @Test
    public void classIsLoadedFromModuleWhenExtraClassPathCannotBeRead() throws Exception {
        // a directory in place of the class file fails to be read on every system and for every user
        assertEquals(true, new File(extraClassPath, CLASS_FILE).mkdirs());
        setExtraClassPath();

        assertEquals(moduleRoot.toURI().toURL(), locationOfHello());
    }

    /**
     * A resource is read after the resource loader has returned it, so the loader must not return a file that
     * cannot be read.
     */
    @Test
    public void resourceIsLoadedFromModuleWhenExtraClassPathCannotBeRead() throws Exception {
        Files.write(new File(moduleRoot, RESOURCE).toPath(), "module".getBytes());
        File extraResource = new File(extraClassPath, RESOURCE);
        Files.write(extraResource.toPath(), "extra".getBytes());
        // not possible e.g. for the root user
        assumeTrue(extraResource.setReadable(false) && !extraResource.canRead());
        setExtraClassPath();

        try (InputStream in = classLoader.getResourceAsStream(RESOURCE)) {
            assertEquals("module", new BufferedReader(new InputStreamReader(in)).readLine());
        }
    }

    private void setExtraClassPath() throws Exception {
        ((HotswapAgentClassLoaderExt) classLoader).$$ha$setExtraClassPath(new URL[]{extraClassPath.toURI().toURL()});
    }

    private URL locationOfHello() throws Exception {
        return classLoader.loadClass(CLASS_NAME).getProtectionDomain().getCodeSource().getLocation();
    }

    private static void copyClassFile(File root) throws Exception {
        File classFile = new File(root, CLASS_FILE);
        assertEquals(true, classFile.getParentFile().mkdirs());
        Files.write(classFile.toPath(), new ClassPool(true).makeClass(CLASS_NAME).toBytecode());
    }
}
