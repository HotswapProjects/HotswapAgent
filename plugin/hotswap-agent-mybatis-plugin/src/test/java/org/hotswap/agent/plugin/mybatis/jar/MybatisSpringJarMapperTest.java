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
package org.hotswap.agent.plugin.mybatis.jar;

import static org.junit.Assert.assertEquals;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import javax.sql.DataSource;

import org.apache.ibatis.io.Resources;
import org.hotswap.agent.plugin.mybatis.BaseTest;
import org.hotswap.agent.plugin.mybatis.MyBatisRefreshCommands;
import org.hotswap.agent.plugin.mybatis.proxy.ProxyReset;
import org.hotswap.agent.util.test.WaitHelper;
import org.junit.AfterClass;
import org.junit.Assert;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.context.ContextConfiguration;
import org.springframework.test.context.junit4.SpringJUnit4ClassRunner;

/**
 * A mapper XML read from a jar is reloaded when its copy in a watched directory changes (#353).
 */
@RunWith(SpringJUnit4ClassRunner.class)
@ContextConfiguration(classes = JarMapperConfiguration.class)
public class MybatisSpringJarMapperTest extends BaseTest {

    @Autowired
    JarMapper mapper;

    @Autowired
    DataSource dataSource;

    @AfterClass
    public static void tearDown() {
        ProxyReset.reset();
    }

    @Before
    public void init() throws Exception {
        runScript(dataSource, "org/hotswap/agent/plugin/mybatis/CreateDB.sql");
    }

    @Test
    public void mapperFromJarIsReloaded() throws Exception {
        assertEquals("User1", mapper.getUserXML("User1").getName1());

        Path mapperFile = Resources.getResourceAsFile(JarMapperConfiguration.MAPPER_RESOURCE).toPath();
        byte[] content = Files.readAllBytes(mapperFile);
        try {
            MyBatisRefreshCommands.reloadFlag = true;
            Files.write(mapperFile, new String(content, StandardCharsets.UTF_8)
                    .replace("where name1 =", "where name2 =").getBytes(StandardCharsets.UTF_8));
            Assert.assertTrue(WaitHelper.waitForCommand(new WaitHelper.Command() {
                @Override
                public boolean result() {
                    return !MyBatisRefreshCommands.reloadFlag;
                }
            }, 7000));
            Thread.sleep(100);

            assertEquals("User2", mapper.getUserXML("User1").getName1());
        } finally {
            // wait for the reload of the restored file, or it would run during the next test class
            MyBatisRefreshCommands.reloadFlag = true;
            Files.write(mapperFile, content);
            WaitHelper.waitForCommand(new WaitHelper.Command() {
                @Override
                public boolean result() {
                    return !MyBatisRefreshCommands.reloadFlag;
                }
            }, 7000);
        }
    }
}
