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
package org.hotswap.agent.plugin.weld;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import org.hotswap.agent.plugin.hotswapper.HotSwapper;
import org.hotswap.agent.plugin.weld.command.BeanClassRefreshAgent;
import org.hotswap.agent.plugin.weld.testBeans.ProxyHello1;
import org.hotswap.agent.plugin.weld.testBeansHotswap.ProxyHello2;
import org.hotswap.agent.util.test.WaitHelper;
import org.jboss.weld.environment.se.Weld;
import org.jboss.weld.environment.se.WeldContainer;
import org.jboss.weld.serialization.spi.ProxyServices;
import org.junit.Test;

import weldtest.ContainerBean;

public class WeldProxyTest {
    @Test
    public void addedMethodUsesInjectedDependencyThroughExistingProxy() throws Exception {
        verifyProxy(new Weld(), ProxyHello1.class);
    }

    @Test
    public void proxyDefinedByContainerServices() throws Exception {
        ContainerProxyServices services = new ContainerProxyServices();
        verifyProxy(new Weld().addServices(services), ContainerBean.class);
        assertTrue(services.loadedBeanProxy);
    }

    private void verifyProxy(Weld weld, Class<?> bean) throws Exception {
        WeldContainer container = weld.initialize();
        try {
            Object proxy = container.instance().select(bean).get();
            assertEquals("ProxyHello1.hello()", bean.getMethod("hello").invoke(proxy));
            try {
                swap(bean, ProxyHello2.class);
                assertEquals("ProxyHello2.hello()", bean.getMethod("hello").invoke(proxy));
                assertEquals("HelloProducer1.hello()", bean.getMethod("added").invoke(proxy));
                proxy.getClass().getDeclaredMethod("added");
            } finally {
                swap(bean, bean);
            }
        } finally {
            weld.shutdown();
        }
    }

    private void swap(Class<?> bean, Class<?> replacement) throws Exception {
        BeanClassRefreshAgent.reloadFlag = true;
        HotSwapper.swapClasses(bean, replacement.getName());
        assertTrue("Weld reload did not finish", WaitHelper.waitForCommand(new WaitHelper.Command() {
            @Override
            public boolean result() {
                return !BeanClassRefreshAgent.reloadFlag;
            }
        }, 5000));
    }

    // Older Weld SE uses ClassLoader directly. Exercise the other branch used by containers.
    private static class ContainerProxyServices extends ClassLoader implements ProxyServices {
        volatile boolean loadedBeanProxy;

        ContainerProxyServices() {
            super(WeldProxyTest.class.getClassLoader());
        }

        @Override
        public boolean supportsClassDefining() {
            return true;
        }

        @Override
        public ClassLoader getClassLoader(Class<?> type) {
            return this;
        }

        @Override
        public Class<?> loadBeanClass(String name) {
            try {
                return loadClass(name);
            } catch (ClassNotFoundException e) {
                throw new IllegalStateException(e);
            }
        }

        @Override
        public Class<?> loadClass(Class<?> original, String name) throws ClassNotFoundException {
            Class<?> proxy = loadClass(name);
            if (original == ContainerBean.class) {
                loadedBeanProxy = true;
            }
            return proxy;
        }

        @Override
        public Class<?> defineClass(Class<?> original, String name, byte[] bytes, int off, int len,
                java.security.ProtectionDomain domain) {
            return defineClass(name, bytes, off, len, domain);
        }

        @Override
        public void cleanup() {
        }
    }
}
