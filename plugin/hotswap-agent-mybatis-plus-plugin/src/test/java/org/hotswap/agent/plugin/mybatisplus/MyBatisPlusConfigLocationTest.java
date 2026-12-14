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
package org.hotswap.agent.plugin.mybatisplus;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import org.hotswap.agent.plugin.mybatis.proxy.SpringProxyReset;
import org.hotswap.agent.plugin.mybatisplus.entity.PlusUser;
import org.hotswap.agent.plugin.mybatisplus.mapper.PlusMapper;
import org.hotswap.agent.plugin.mybatisplus.mapper.PlusMapper2;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.junit.jupiter.SpringExtension;

/**
 * A changed mapper is used when MyBatis-Plus reads its mappers from a configuration file, the config-location.
 */
@ExtendWith(SpringExtension.class)
@SpringBootTest(classes = Application.class,
        properties = {"spring.config.location=classpath:application-plus.properties",
                "spring.datasource.url=jdbc:h2:mem:configlocation",
                "mybatis-plus.config-location=classpath:org/hotswap/agent/plugin/mybatisplus/mybatis-config.xml",
                "mybatis-plus.mapper-locations=classpath*:none/*.xml"})
public class MyBatisPlusConfigLocationTest extends BaseTest {

    @Autowired
    PlusMapper plusMapper;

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
    public void changedMapperXmlIsUsed() throws Exception {
        assertEquals("User1", plusMapper.getUserXML("User1").getName1());

        swapMapper("org/hotswap/agent/plugin/mybatisplus/PlusMapper2.xml", "PlusMapper.xml");

        assertEquals("User2", plusMapper.getUserXML("User1").getName1());
    }

    @Test
    public void changedMapperInterfaceIsUsed() throws Exception {
        assertEquals("User2", plusMapper.getUser("User1").getName2());

        swapClasses(PlusMapper.class, PlusMapper2.class.getName());

        PlusUser user = plusMapper.getUser("User1");
        assertEquals("User2", user.getName1());
        assertNull(user.getName2());
    }
}
