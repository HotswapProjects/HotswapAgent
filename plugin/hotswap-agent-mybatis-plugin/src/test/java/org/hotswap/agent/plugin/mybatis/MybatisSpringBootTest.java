package org.hotswap.agent.plugin.mybatis;

import org.apache.ibatis.binding.BindingException;
import org.apache.ibatis.io.Resources;
import org.apache.ibatis.session.SqlSessionFactory;
import org.hotswap.agent.logging.AgentLogger;
import org.hotswap.agent.plugin.mybatis.newmapper.NewXmlUserMapper;
import org.hotswap.agent.plugin.mybatis.proxy.ProxyReset;
import org.hotswap.agent.plugin.mybatis.springboot.*;
import org.hotswap.agent.util.test.WaitHelper;
import org.junit.AfterClass;
import org.junit.BeforeClass;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.ApplicationContext;
import org.springframework.test.context.junit4.SpringRunner;

import java.io.File;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;

import static org.junit.Assert.*;

@RunWith(SpringRunner.class)
@SpringBootTest(classes = Application.class, properties = "spring.config.location=classpath:application.properties")
public class MybatisSpringBootTest extends BaseTest {

    private static AgentLogger LOGGER = AgentLogger.getLogger(MybatisSpringBootTest.class);

    @Autowired
    ApplicationContext applicationContext;

    @Autowired
    BootUserMapper bootUserMapper;
    @Autowired
    BootUserNotXmlMapper bootUserNotXmlMapper;
    @Autowired
    SqlSessionFactory sqlSessionFactory;

    @BeforeClass
    public static void setup() throws Exception {
        File f = Resources.getResourceAsFile("swapXML/BootUserMapper1.xml");
        Files.copy(f.toPath(), f.toPath().getParent().resolve("BootUserMapper.xml"), StandardCopyOption.REPLACE_EXISTING);
    }

    @AfterClass
    public static void tearDown() throws Exception {
        ProxyReset.reset();
        File f = Resources.getResourceAsFile("swapXML/BootUserMapper1.xml");
        Files.copy(f.toPath(), f.toPath().getParent().resolve("BootUserMapper.xml"), StandardCopyOption.REPLACE_EXISTING);
    }

    @Test
    public void testUserFromXML() throws Exception {
        BootUser bootUser = bootUserMapper.getUserXML("jim");
        assertEquals("jim", bootUser.getName());

        swapMapper("swapXML/BootUserMapper2.xml", "BootUserMapper.xml");
        bootUser = bootUserMapper.getUserXML("jim");
        assertNull(bootUser.getName());
        assertNotNull(bootUser.getEmail());
        // the short id is not ambiguous after the statement is loaded again
        assertNotNull(sqlSessionFactory.getConfiguration().getMappedStatement("getUserXML"));
    }


    @Test
    public void testUserFromAnnotation() throws Exception {
        BootUser bootUser = bootUserMapper.getUser("jim");
        assertEquals("jim", bootUser.getName());
        assertNotNull(bootUser.getEmail());
        assertNotNull(bootUser.getPhone());

        swapClasses(BootUserMapper.class, BootUserMapper2.class.getName());

        BootUser bootUserAfterSwap = bootUserMapper.getUser("jim");
        assertNull(bootUserAfterSwap.getName());
        assertNull(bootUserAfterSwap.getEmail());
        assertNotNull(bootUserAfterSwap.getPhone());
    }

    @Test
    public void testUserFromAnnotationNotXml() throws Exception {
        BootUser bootUser = bootUserNotXmlMapper.getUser("jim");
        assertEquals("jim", bootUser.getName());
        assertNotNull(bootUser.getEmail());
        assertNotNull(bootUser.getPhone());

        swapClasses(BootUserNotXmlMapper.class, BootUserNotXmlMapper2.class.getName());

        BootUser bootUserAfterSwap = bootUserNotXmlMapper.getUser("jim");
        assertNull(bootUserAfterSwap.getName());
        assertNull(bootUserAfterSwap.getEmail());
        assertNotNull(bootUserAfterSwap.getPhone());
    }

    @Test
    public void testNewMapper() throws Exception {
        assertEquals("1122", callNewMapper(applicationContext,
                Application.class.getPackage().getName() + ".NewBootUserMapper"));
    }

    @Test
    public void testNewMapperWithXmlInMapperLocations() throws Exception {
        String className = Application.class.getPackage().getName() + ".NewLocationUserMapper";
        File xml = createMapperXml("swapXML/NewLocationUserMapper.xml", className);
        try {
            assertEquals("1122", callNewMapper(applicationContext, NewXmlUserMapper.class, className));
        } finally {
            xml.delete();
        }
    }

    @Test
    public void testNewMapperWithXmlNextToIt() throws Exception {
        String className = Application.class.getPackage().getName() + ".NewPackageUserMapper";
        File xml = createMapperXml(className.replace('.', '/') + ".xml", className);
        try {
            assertEquals("1122", callNewMapper(applicationContext, NewXmlUserMapper.class, className));
        } finally {
            xml.delete();
        }
    }

    @Test
    public void testNewXmlNextToMapper() throws Exception {
        final BootLateXmlMapper mapper = applicationContext.getBean(BootLateXmlMapper.class);
        File xml = createMapperXml(BootLateXmlMapper.class.getName().replace('.', '/') + ".xml",
                BootLateXmlMapper.class.getName());
        try {
            assertTrue(WaitHelper.waitForCommand(new WaitHelper.Command() {
                @Override
                public boolean result() {
                    try {
                        return "1122".equals(mapper.getPhone("jim"));
                    } catch (BindingException e) {
                        return false;
                    }
                }
            }, 10000));
        } finally {
            xml.delete();
        }
    }
}
