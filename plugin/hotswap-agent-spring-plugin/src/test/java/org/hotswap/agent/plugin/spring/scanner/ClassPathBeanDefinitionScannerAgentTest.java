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
package org.hotswap.agent.plugin.spring.scanner;

import org.hotswap.agent.javassist.ClassPool;
import org.hotswap.agent.javassist.CtClass;
import org.hotswap.agent.plugin.spring.BaseTestUtil;
import org.hotswap.agent.plugin.spring.reload.SpringChangedAgent;
import org.hotswap.agent.plugin.spring.scanner.custom.NamingScanner;
import org.hotswap.agent.plugin.spring.scanner.newbean.NewNamedBean;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.springframework.beans.BeanWrapperImpl;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;

import java.io.File;
import java.nio.file.Files;

import static org.junit.Assert.assertEquals;

/**
 * A new class of a base package that a subclass of ClassPathBeanDefinitionScanner scans (issue #425).
 */
public class ClassPathBeanDefinitionScannerAgentTest {

    private static final String BASE_PACKAGE = NamingScanner.class.getPackage().getName();

    private AnnotationConfigApplicationContext context;

    @Before
    public void before() {
        BaseTestUtil.configMaxReloadTimes();
        context = new AnnotationConfigApplicationContext();
    }

    @After
    public void after() {
        SpringChangedAgent.destroyBeanFactory(context.getDefaultListableBeanFactory());
        context.close();
    }

    /**
     * The subclass changes the definitions it has scanned, so it has to scan the new class itself.
     */
    @Test
    public void scannerSubclassScansNewClass() throws Exception {
        new NamingScanner(context).scan(BASE_PACKAGE);

        assertEquals("scanned", nameOfNewBean("NewNamedBean"));
    }

    /**
     * The new class is offered to every scanner of the base package, not only to the first one.
     */
    @Test
    public void secondScannerOfBasePackageScansNewClass() throws Exception {
        context.scan(BASE_PACKAGE);
        new NamingScanner(context).scan(BASE_PACKAGE);

        assertEquals("scanned", nameOfNewBean("NewSecondBean"));
    }

    // adds NewNamedBean under another name to the base package, as a class that the package does not have yet
    private Object nameOfNewBean(String simpleName) throws Exception {
        context.refresh();
        SpringChangedAgent.getInstance(context.getDefaultListableBeanFactory());

        String className = BASE_PACKAGE + "." + simpleName;
        CtClass ctClass = new ClassPool(true).get(NewNamedBean.class.getName());
        ctClass.setName(className);
        byte[] classDefinition = ctClass.toBytecode();
        File classFile = new File(new File(NamingScanner.class.getResource("NamingScanner.class").toURI())
                .getParentFile(), simpleName + ".class");
        Files.write(classFile.toPath(), classDefinition);
        try {
            new ClassPathBeanRefreshCommand(getClass().getClassLoader(), BASE_PACKAGE, className.replace('.', '/'),
                    classDefinition, null).executeCommand();
            SpringChangedAgent.reload(System.currentTimeMillis());

            return new BeanWrapperImpl(context.getBean(Class.forName(className))).getPropertyValue("name");
        } finally {
            // The watcher may have scheduled a reload of the class file as well. Without the file it would wait 5 seconds
            // for it, and block the reloads of the next test.
            BaseTestUtil.waitForReloadQueueEmpty();
            classFile.delete();
        }
    }
}
