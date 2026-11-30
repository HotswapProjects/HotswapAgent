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
package org.hotswap.agent.plugin.spring.transaction;

import javax.sql.DataSource;

import org.hotswap.agent.plugin.spring.BaseTestUtil;
import org.hotswap.agent.plugin.spring.ClassSwappingRule;
import org.hotswap.agent.plugin.spring.reload.SpringChangedAgent;
import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.springframework.beans.factory.support.DefaultListableBeanFactory;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.annotation.EnableTransactionManagement;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import static org.junit.Assert.assertNotSame;
import static org.junit.Assert.assertTrue;

/**
 * Regression test for https://github.com/HotswapProjects/HotswapAgent/issues/771. A reload creates the data source
 * and the transaction manager again. The transaction interceptor kept the old transaction manager in its cache.
 */
public class RecreatedTransactionManagerTest {

    @Configuration
    @EnableTransactionManagement
    public static class TransactionConfiguration {
        @Bean
        public ClassProxiedDataSource dataSource() {
            return new ClassProxiedDataSource();
        }

        @Bean
        public DataSourceTransactionManager transactionManager(DataSource dataSource) {
            return new DataSourceTransactionManager(dataSource);
        }

        @Bean
        public TransactionalService transactionalService() {
            return new TransactionalService();
        }
    }

    public static class TransactionalService {
        // the transaction manager binds the connection of the transaction to its data source
        @Transactional
        public boolean hasConnectionOf(DataSource dataSource) {
            return TransactionSynchronizationManager.hasResource(dataSource);
        }
    }

    @Rule
    public ClassSwappingRule swappingRule = new ClassSwappingRule();

    private AnnotationConfigApplicationContext context;

    @Before
    public void before() {
        BaseTestUtil.configMaxReloadTimes();
        context = new AnnotationConfigApplicationContext(TransactionConfiguration.class);
        DefaultListableBeanFactory beanFactory = (DefaultListableBeanFactory) context.getBeanFactory();
        SpringChangedAgent.getInstance(beanFactory);
        swappingRule.setBeanFactory(beanFactory);
    }

    @After
    public void after() {
        // unregister before close, so later reloads in other tests do not hit this closed context
        SpringChangedAgent.destroyBeanFactory((DefaultListableBeanFactory) context.getBeanFactory());
        context.close();
    }

    @Test
    public void transactionUsesTransactionManagerCreatedAgain() throws Exception {
        DataSource dataSource = context.getBean(DataSource.class);
        assertTrue(context.getBean(TransactionalService.class).hasConnectionOf(dataSource));

        swappingRule.swapClasses(ClassProxiedDataSource.class, ClassProxiedDataSourceBak.class, 1);

        DataSource newDataSource = context.getBean(DataSource.class);
        assertNotSame(dataSource, newDataSource);
        assertTrue(context.getBean(TransactionalService.class).hasConnectionOf(newDataSource));
    }
}
