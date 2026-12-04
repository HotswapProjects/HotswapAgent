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
package org.hotswap.agent.plugin.mybatis.configlocation;

import static org.junit.Assert.assertEquals;

import java.io.File;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;

import javax.sql.DataSource;

import org.apache.ibatis.io.Resources;
import org.apache.ibatis.session.SqlSessionFactory;
import org.hotswap.agent.plugin.mybatis.BaseTest;
import org.hotswap.agent.plugin.mybatis.proxy.ProxyReset;
import org.junit.AfterClass;
import org.junit.Before;
import org.junit.BeforeClass;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.context.ContextConfiguration;
import org.springframework.test.context.junit4.SpringJUnit4ClassRunner;

/**
 * A changed mapper is used by the mapper bean when the SqlSessionFactoryBean has a configLocation.
 */
@RunWith(SpringJUnit4ClassRunner.class)
@ContextConfiguration(classes = ConfigLocationConfiguration.class)
public class MybatisSpringConfigLocationTest extends BaseTest {

    @Autowired
    ConfigLocationMapper mapper;

    @Autowired
    ConfigFileMapper configFileMapper;

    @Autowired
    DataSource dataSource;

    @Autowired
    SqlSessionFactory sqlSessionFactory;

    @BeforeClass
    public static void setup() throws Exception {
        copyFirstVersion("ConfigLocationMapper");
        copyFirstVersion("ConfigFileMapper");
    }

    private static void copyFirstVersion(String mapper) throws Exception {
        File f = Resources.getResourceAsFile("configlocation/" + mapper + "1.xml");
        Files.copy(f.toPath(), f.toPath().getParent().resolve(mapper + ".xml"), StandardCopyOption.REPLACE_EXISTING);
    }

    @AfterClass
    public static void tearDown() {
        ProxyReset.reset();
    }

    @Before
    public void init() throws Exception {
        runScript(dataSource, "org/hotswap/agent/plugin/mybatis/CreateDB.sql");
    }

    @Test
    public void changedMapperXmlIsUsed() throws Exception {
        assertEquals("User1", mapper.getUserXML("User1").getName1());

        swapMapper("configlocation/ConfigLocationMapper2.xml", "ConfigLocationMapper.xml");

        assertEquals("User2", mapper.getUserXML("User1").getName1());
        // the plugin of the factory bean is not added again
        assertEquals(1, sqlSessionFactory.getConfiguration().getInterceptors().size());
    }

    @Test
    public void changedMapperXmlOfConfigFileIsUsed() throws Exception {
        assertEquals("User1", configFileMapper.getUserXML("User1").getName1());

        swapMapper("configlocation/ConfigFileMapper2.xml", "ConfigFileMapper.xml");

        assertEquals("User2", configFileMapper.getUserXML("User1").getName1());
    }

    @Test
    public void fixedMapperXmlOfConfigFileIsUsed() throws Exception {
        // the statement waits for a result map that does not exist, until the file is fixed
        swapMapper("configlocation/ConfigFileMapperBroken.xml", "ConfigFileMapper.xml");
        swapMapper("configlocation/ConfigFileMapper1.xml", "ConfigFileMapper.xml");

        assertEquals("User1", configFileMapper.getUserXML("User1").getName1());
    }

    @Test
    public void changedMapperInterfaceIsUsed() throws Exception {
        assertEquals("User1", mapper.getUser("User1").getName1());

        swapClasses(ConfigLocationMapper.class, ConfigLocationMapper2.class.getName());

        assertEquals("User2", mapper.getUser("User1").getName1());
    }
}
