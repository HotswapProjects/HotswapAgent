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
import org.junit.Test;

public class WeldProxyTest {
    @Test
    public void addedMethodUsesInjectedDependencyThroughExistingProxy() throws Exception {
        verifyProxy(new Weld(), ProxyHello1.class);
    }

    static void verifyProxy(Weld weld, Class<?> bean) throws Exception {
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

    private static void swap(Class<?> bean, Class<?> replacement) throws Exception {
        BeanClassRefreshAgent.reloadFlag = true;
        HotSwapper.swapClasses(bean, replacement.getName());
        assertTrue("Weld reload did not finish", WaitHelper.waitForCommand(new WaitHelper.Command() {
            @Override
            public boolean result() {
                return !BeanClassRefreshAgent.reloadFlag;
            }
        }, 5000));
    }
}
