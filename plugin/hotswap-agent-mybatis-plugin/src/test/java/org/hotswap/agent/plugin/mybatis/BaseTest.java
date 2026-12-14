package org.hotswap.agent.plugin.mybatis;

import org.apache.ibatis.binding.BindingException;
import org.apache.ibatis.io.Resources;
import org.apache.ibatis.jdbc.ScriptRunner;
import org.hotswap.agent.javassist.ClassPool;
import org.hotswap.agent.javassist.CtClass;
import org.hotswap.agent.plugin.hotswapper.HotSwapper;
import org.hotswap.agent.plugin.mybatis.newmapper.NewUserMapper;
import org.hotswap.agent.plugin.spring.reload.SpringChangedReloadCommand;
import org.hotswap.agent.util.test.WaitHelper;
import org.springframework.beans.BeansException;
import org.springframework.context.ApplicationContext;

import javax.sql.DataSource;
import java.beans.Introspector;
import java.io.File;
import java.io.IOException;
import java.io.Reader;
import java.lang.reflect.InvocationTargetException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.sql.Connection;
import java.sql.SQLException;

import static org.junit.Assert.assertTrue;

public class BaseTest {

    protected static void runScript(DataSource ds, String resource) throws IOException, SQLException {
        try (Connection connection = ds.getConnection()) {
            ScriptRunner runner = new ScriptRunner(connection);
            runner.setAutoCommit(true);
            runner.setStopOnError(false);
            runner.setLogWriter(null);
            runner.setErrorLogWriter(null);
            runScript(runner, resource);
        }
    }

    private static void runScript(ScriptRunner runner, String resource)
            throws IOException, SQLException {
        try (Reader reader = Resources.getResourceAsReader(resource)) {
            runner.runScript(reader);
        }
    }

    protected static void swapMapper(String mapperNew)  throws Exception {
        swapMapper(mapperNew, "Mapper.xml");
    }


    protected static void swapMapper(String mapperNew, String dstMapperName) throws Exception {
        MyBatisRefreshCommands.reloadFlag = true;
        File f = Resources.getResourceAsFile(mapperNew);
        Files.copy(f.toPath(), f.toPath().getParent().resolve(dstMapperName), StandardCopyOption.REPLACE_EXISTING);
        assertTrue(WaitHelper.waitForCommand(new WaitHelper.Command() {
            @Override
            public boolean result() throws Exception {
                return !MyBatisRefreshCommands.reloadFlag;
            }
        }, 7000 )); // Repository is regenerated within 2*DeltaSpikePlugin.WAIT_ON_REDEFINE

        // TODO do not know why sleep is needed, maybe a separate thread in owb refresh?
        Thread.sleep(100);
    }


    public static void swapClasses(Class original, String swap) throws Exception {
        MyBatisRefreshCommands.reloadFlag = true;
        HotSwapper.swapClasses(original, swap);
        assertTrue(WaitHelper.waitForCommand(new WaitHelper.Command() {
            @Override
            public boolean result() throws Exception {
                return !MyBatisRefreshCommands.reloadFlag;
            }
        }));
    }

    /**
     * Add a mapper interface that the application does not have yet and call it as soon as it is a bean.
     */
    protected static Object callNewMapper(ApplicationContext applicationContext, String className)
            throws Exception {
        return callNewMapper(applicationContext, NewUserMapper.class, className);
    }

    /**
     * @param template the mapper interface that is copied under the given name
     */
    protected static Object callNewMapper(final ApplicationContext applicationContext, Class<?> template,
                                          String className) throws Exception {
        CtClass ctClass = new ClassPool(true).get(template.getName());
        ctClass.setName(className);
        File classFile = new File(Resources.getResourceAsFile("application.properties").getParentFile(),
                className.replace('.', '/') + ".class");
        Files.write(classFile.toPath(), ctClass.toBytecode());
        try {
            // the class must not be loaded here: only a class that is not loaded yet is a new class for the plugin
            final String beanName = Introspector.decapitalize(className.substring(className.lastIndexOf('.') + 1));
            final Object[] phone = new Object[1];
            assertTrue(WaitHelper.waitForCommand(new WaitHelper.Command() {
                @Override
                public boolean result() throws Exception {
                    try {
                        Object mapper = applicationContext.getBean(beanName);
                        phone[0] = mapper.getClass().getMethod("getPhone", String.class).invoke(mapper, "jim");
                        return true;
                    } catch (BeansException e) {
                        return false;
                    } catch (InvocationTargetException e) {
                        // the mapper XML is not loaded yet
                        if (e.getCause() instanceof BindingException) {
                            return false;
                        }
                        throw e;
                    }
                }
            }, 10000));
            return phone[0];
        } finally {
            // A reload that was running may have made the bean already, while the reload for the file still waits.
            // Without the file it would wait 5 s for it, and hold up the reloads of the next test.
            WaitHelper.waitForCommand(new WaitHelper.Command() {
                @Override
                public boolean result() {
                    return SpringChangedReloadCommand.isEmptyTask();
                }
            }, 5000);
            classFile.delete();
        }
    }

    /**
     * Write a mapper XML with the statement of NewXmlUserMapper.
     *
     * @param path      the path of the file in the class path
     * @param namespace the name of the mapper interface
     */
    protected static File createMapperXml(String path, String namespace) throws Exception {
        File xml = new File(Resources.getResourceAsFile("application.properties").getParentFile(), path);
        Files.write(xml.toPath(), ("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n"
                + "<!DOCTYPE mapper PUBLIC \"-//mybatis.org//DTD Mapper 3.0//EN\""
                + " \"http://mybatis.org/dtd/mybatis-3-mapper.dtd\">\n"
                + "<mapper namespace=\"" + namespace + "\">\n"
                + "    <select id=\"getPhone\" resultType=\"string\">\n"
                + "        select phone from `boot_user` where name = #{name}\n"
                + "    </select>\n"
                + "</mapper>\n").getBytes(StandardCharsets.UTF_8));
        return xml;
    }
}
