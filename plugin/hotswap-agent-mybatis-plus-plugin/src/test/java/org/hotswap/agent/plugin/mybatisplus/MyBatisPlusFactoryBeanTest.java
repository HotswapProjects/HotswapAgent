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

import java.io.IOException;

import javax.sql.DataSource;

import org.hotswap.agent.plugin.mybatis.proxy.SpringProxyReset;
import org.hotswap.agent.plugin.mybatisplus.mapper.PlusMapper;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.core.io.support.PathMatchingResourcePatternResolver;
import org.springframework.test.context.junit.jupiter.SpringExtension;

import com.baomidou.mybatisplus.extension.spring.MybatisSqlSessionFactoryBean;

/**
 * A changed mapper XML is used when the application builds its own MybatisSqlSessionFactoryBean and sets no
 * configuration: the factory bean creates one.
 */
@ExtendWith(SpringExtension.class)
@SpringBootTest(classes = {Application.class, MyBatisPlusFactoryBeanTest.FactoryBeanConfiguration.class},
        properties = {"spring.config.location=classpath:application-plus.properties",
                "spring.datasource.url=jdbc:h2:mem:factorybean"})
public class MyBatisPlusFactoryBeanTest extends BaseTest {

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
    public void changedMapperIsUsed() throws Exception {
        assertEquals("User1", plusMapper.getUserXML("User1").getName1());

        swapMapper("org/hotswap/agent/plugin/mybatisplus/PlusMapper2.xml", "PlusMapper.xml");

        assertEquals("User2", plusMapper.getUserXML("User1").getName1());
    }

    @TestConfiguration
    static class FactoryBeanConfiguration {
        @Bean
        public MybatisSqlSessionFactoryBean sqlSessionFactory(DataSource dataSource) throws IOException {
            MybatisSqlSessionFactoryBean factoryBean = new MybatisSqlSessionFactoryBean();
            factoryBean.setDataSource(dataSource);
            factoryBean.setMapperLocations(new PathMatchingResourcePatternResolver()
                    .getResources("classpath:org/hotswap/agent/plugin/mybatisplus/*Mapper.xml"));
            return factoryBean;
        }
    }
}
