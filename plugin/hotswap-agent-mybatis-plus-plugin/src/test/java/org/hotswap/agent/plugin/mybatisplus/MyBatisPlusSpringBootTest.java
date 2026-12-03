package org.hotswap.agent.plugin.mybatisplus;

import org.apache.ibatis.io.Resources;
import org.apache.ibatis.session.SqlSession;
import org.apache.ibatis.session.SqlSessionFactory;
import org.hotswap.agent.logging.AgentLogger;
import org.hotswap.agent.plugin.mybatis.MyBatisRefreshCommands;
import org.hotswap.agent.plugin.mybatis.proxy.SpringProxyReset;
import org.hotswap.agent.plugin.mybatisplus.entity.PlusUser;
import org.hotswap.agent.plugin.mybatisplus.entity.PlusUser2;
import org.hotswap.agent.plugin.mybatisplus.mapper.PlusMapper;
import org.hotswap.agent.plugin.mybatisplus.mapper.PlusMapper2;
import org.hotswap.agent.util.test.WaitHelper;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.ApplicationContext;
import org.springframework.test.context.junit.jupiter.SpringExtension;

import javax.sql.DataSource;
import java.io.File;
import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;

import static org.junit.jupiter.api.Assertions.*;

@ExtendWith(SpringExtension.class)
@SpringBootTest(classes = Application.class, properties = "spring.config.location=classpath:application-plus.properties")
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
public class MyBatisPlusSpringBootTest extends BaseTest {

    private static AgentLogger LOGGER = AgentLogger.getLogger(MyBatisPlusSpringBootTest.class);

    @Autowired
    ApplicationContext applicationContext;

    @Autowired
    PlusMapper plusMapper;

    @Autowired
    private DataSource dataSource;

    @BeforeAll
    public static void setup() throws Exception {
        initMapper();
    }

    @AfterAll
    public static void tearDown() throws Exception {
        restoreFirstVersions();
        SpringProxyReset.reset();
    }


    @Test
    @Order(1)
    public void testUserDynamicSql() throws Exception {
        PlusUser user = plusMapper.selectById(1);
        assertEquals("User1", user.getName1());

        // add a column for
        SqlSessionFactory sqlSessionFactory = applicationContext.getBean(SqlSessionFactory.class);
        runScript(dataSource, "org/hotswap/agent/plugin/mybatisplus/AddColumn.sql");
        // noting change
        try (SqlSession sqlSession = sqlSessionFactory.openSession()) {
            PlusMapper mapper = sqlSession.getMapper(PlusMapper.class);
            assertEquals("User1", mapper.selectById(1).getName1());

            // assert gender not exi
            // st
            boolean genderFieldExist = true;
            try {
                user.getClass().getDeclaredField("gender");
            }catch (NoSuchFieldException e) {
                genderFieldExist = false;
            }
            assertFalse(genderFieldExist);
        }

        // after swap, the user should have gender field. and selectById should have gender column
        swapClasses(PlusUser.class, PlusUser2.class.getName());
        PlusUser user2 = plusMapper.selectById(1);

        assertEquals("User1", user2.getName1());
        Field gender = user2.getClass().getDeclaredField("gender");
        gender.setAccessible(true);
        assertEquals("male", gender.get(user2));
    }

    @Test
    @Order(2)
    public void testUserFromXML() throws Exception {
        PlusUser user = plusMapper.getUserXML("User1");
        assertEquals("User1", user.getName1());
        swapMapper("org/hotswap/agent/plugin/mybatisplus/PlusMapper2.xml", "PlusMapper.xml");

        PlusUser user2 = plusMapper.getUserXML("User1");
        assertEquals("User2", user2.getName1());
        // the short id is not ambiguous after the statement is loaded again
        assertNotNull(applicationContext.getBean(SqlSessionFactory.class).getConfiguration()
                .getMappedStatement("getUserXML"));
    }

    @Test
    public void testUserFromAnnotation() throws Exception {
        PlusUser user = plusMapper.getUser("User1");
        assertEquals("User2", user.getName2());
        assertNotNull(user.getName1());
        assertNotNull(user.getId());

        swapClasses(PlusMapper.class, PlusMapper2.class.getName());

        PlusUser userSwap = plusMapper.getUser("User1");
        assertEquals("User2", userSwap.getName1());
        assertNull(userSwap.getName2());
        assertNull(userSwap.getId());
    }

    /**
     * A new mapper XML in a directory of the mapper locations is loaded (issue #425).
     */
    @Test
    public void testNewMapperXml() throws Exception {
        File xml = new File(Resources.getResourceAsFile("org/hotswap/agent/plugin/mybatisplus/PlusMapper.xml")
                .getParentFile(), "NewPlusMapper.xml");
        MyBatisRefreshCommands.reloadFlag = true;
        Files.write(xml.toPath(), ("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n"
                + "<!DOCTYPE mapper PUBLIC \"-//mybatis.org//DTD Mapper 3.0//EN\""
                + " \"http://mybatis.org/dtd/mybatis-3-mapper.dtd\">\n"
                + "<mapper namespace=\"newPlusMapper\">\n"
                + "    <select id=\"getName1\" resultType=\"string\">select name1 from users where id = 1</select>\n"
                + "</mapper>\n").getBytes(StandardCharsets.UTF_8));
        try {
            assertTrue(WaitHelper.waitForCommand(new WaitHelper.Command() {
                @Override
                public boolean result() {
                    // not during a reload, when hasStatement removes the statement
                    return !MyBatisRefreshCommands.reloadFlag && applicationContext.getBean(SqlSessionFactory.class)
                            .getConfiguration().hasStatement("newPlusMapper.getName1");
                }
            }, 5000));
        } finally {
            xml.delete();
        }
    }
}
