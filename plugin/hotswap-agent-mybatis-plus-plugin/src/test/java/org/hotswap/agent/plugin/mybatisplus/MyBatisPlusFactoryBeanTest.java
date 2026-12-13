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

import org.apache.ibatis.session.SqlSessionFactory;
import org.hotswap.agent.plugin.mybatis.proxy.SpringProxyReset;
import org.hotswap.agent.plugin.mybatisplus.mapper.PlusMapper;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.BeanWrapper;
import org.springframework.beans.BeanWrapperImpl;
import org.springframework.beans.factory.FactoryBean;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.core.io.support.PathMatchingResourcePatternResolver;
import org.springframework.test.context.junit.jupiter.SpringExtension;
import org.springframework.util.ClassUtils;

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
        @SuppressWarnings("unchecked")
        public FactoryBean<SqlSessionFactory> sqlSessionFactory(DataSource dataSource) throws IOException {
            // MyBatis-Plus 3.5.17 moved the factory bean from extension.spring to spring.
            String className = ClassUtils.isPresent("com.baomidou.mybatisplus.spring.MybatisSqlSessionFactoryBean", null)
                    ? "com.baomidou.mybatisplus.spring.MybatisSqlSessionFactoryBean"
                    : "com.baomidou.mybatisplus.extension.spring.MybatisSqlSessionFactoryBean";
            BeanWrapper factoryBean = new BeanWrapperImpl(ClassUtils.resolveClassName(className, null));
            factoryBean.setPropertyValue("dataSource", dataSource);
            factoryBean.setPropertyValue("mapperLocations", new PathMatchingResourcePatternResolver()
                    .getResources("classpath:org/hotswap/agent/plugin/mybatisplus/*Mapper.xml"));
            return (FactoryBean<SqlSessionFactory>) factoryBean.getWrappedInstance();
        }
    }
}
