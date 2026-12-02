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
package org.hotswap.agent.plugin.mybatis.cached;

import static org.junit.Assert.assertEquals;

import java.io.File;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;

import javax.sql.DataSource;

import org.apache.ibatis.io.Resources;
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
 * A mapper XML that MyBatis reads as a stream without a file is reloaded, e.g. a mapper of the configuration file on
 * Tomcat, whose class loader returns the resources from its cache (#443).
 */
@RunWith(SpringJUnit4ClassRunner.class)
@ContextConfiguration(classes = CachedResourceConfiguration.class)
public class MybatisSpringCachedResourceTest extends BaseTest {

    @Autowired
    CachedMapper mapper;

    @Autowired
    DataSource dataSource;

    @BeforeClass
    public static void setup() throws Exception {
        File f = Resources.getResourceAsFile("cached/CachedMapper1.xml");
        Files.copy(f.toPath(), f.toPath().getParent().resolve("CachedMapper.xml"), StandardCopyOption.REPLACE_EXISTING);
        Resources.setDefaultClassLoader(
                new CachedResourceConfiguration.CachingClassLoader(MybatisSpringCachedResourceTest.class.getClassLoader()));
    }

    @AfterClass
    public static void tearDown() throws Exception {
        Resources.setDefaultClassLoader(null);
        ProxyReset.reset();
        Files.delete(Resources.getResourceAsFile("cached/CachedMapper.xml").toPath());
    }

    @Before
    public void init() throws Exception {
        runScript(dataSource, "org/hotswap/agent/plugin/mybatis/CreateDB.sql");
    }

    @Test
    public void changedMapperXmlIsUsed() throws Exception {
        assertEquals("User1", mapper.getUserXML("User1").getName1());

        swapMapper("cached/CachedMapper2.xml", "CachedMapper.xml");

        assertEquals("User2", mapper.getUserXML("User1").getName1());
    }
}
