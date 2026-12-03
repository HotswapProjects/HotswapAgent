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
package org.hotswap.agent.plugin.mybatis;

import org.hotswap.agent.plugin.mybatis.mapperscan.MapperScanApplication;
import org.hotswap.agent.plugin.mybatis.mapperscan.mapper.ScanUserMapper;
import org.hotswap.agent.plugin.mybatis.proxy.ProxyReset;
import org.junit.AfterClass;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.ApplicationContext;
import org.springframework.test.context.junit4.SpringRunner;

import static org.junit.Assert.assertEquals;

/**
 * A mapper interface added to a package of @MapperScan is a mapper bean (issue #425).
 */
@RunWith(SpringRunner.class)
@SpringBootTest(classes = MapperScanApplication.class, properties = {
        "spring.config.location=classpath:application.properties", "spring.datasource.url=jdbc:h2:mem:mapperscan"})
public class MybatisSpringBootMapperScanTest extends BaseTest {

    @Autowired
    ApplicationContext applicationContext;

    @AfterClass
    public static void tearDown() {
        ProxyReset.reset();
    }

    @Test
    public void testNewMapper() throws Exception {
        assertEquals("1122", callNewMapper(applicationContext,
                ScanUserMapper.class.getPackage().getName() + ".NewScanUserMapper"));
    }
}
