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

import static org.junit.Assert.assertTrue;

import org.jboss.weld.environment.se.Weld;
import org.jboss.weld.serialization.spi.ProxyServices;
import org.junit.Test;

import weldtest.ContainerBean;

/**
 * Needs the API of Weld 3, the Weld2 profile does not compile this class.
 */
public class WeldContainerProxyTest {
    @Test
    public void proxyDefinedByContainerServices() throws Exception {
        ContainerProxyServices services = new ContainerProxyServices();
        WeldProxyTest.verifyProxy(new Weld().addServices(services), ContainerBean.class);
        assertTrue(services.loadedBeanProxy);
    }

    // Older Weld SE uses ClassLoader directly. Exercise the other branch used by containers.
    private static class ContainerProxyServices extends ClassLoader implements ProxyServices {
        volatile boolean loadedBeanProxy;

        ContainerProxyServices() {
            super(WeldContainerProxyTest.class.getClassLoader());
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
