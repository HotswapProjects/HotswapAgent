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
package org.hotswap.agent.plugin.weld_jakarta;

import java.io.Serializable;
import java.util.HashMap;
import java.util.Map;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.context.Dependent;
import jakarta.enterprise.context.SessionScoped;
import jakarta.enterprise.inject.spi.Bean;
import jakarta.enterprise.inject.spi.BeanManager;
import org.hotswap.agent.plugin.cdi.HaCdiCommons;
import org.hotswap.agent.plugin.weld_jakarta.beans.ContextualReloadHelper;
import org.hotswap.agent.plugin.weld_jakarta.beans.WeldHotswapContext;
import org.jboss.weld.context.bound.BoundSessionContext;
import org.jboss.weld.environment.se.Weld;
import org.jboss.weld.environment.se.WeldContainer;
import org.junit.Test;

import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

public class WeldContextTest {
    @SessionScoped
    public static class SessionBean implements Serializable {
        private static final long serialVersionUID = 1L;
    }

    @Test
    public void sessionInstanceIsTrackedAndCanBeReloadedBetweenRequests() {
        Weld weld = new Weld().disableDiscovery().addBeanClass(SessionBean.class);
        WeldContainer container = weld.initialize();
        try {
            BoundSessionContext session = container.select(BoundSessionContext.class).get();
            BeanManager manager = container.getBeanManager();
            assertTrue(manager.getContext(ApplicationScoped.class) instanceof WeldHotswapContext);
            assertTrue(manager.getContext(Dependent.class) instanceof WeldHotswapContext);
            Bean<?> bean = manager.resolve(manager.getBeans(SessionBean.class));
            Map<String, Object> store = new HashMap<>();
            session.associate(store);
            session.activate();
            Object instance;
            try {
                instance = create(session, manager, bean);
            } finally {
                session.deactivate();
                session.dissociate(store);
            }
            assertTrue(HaCdiCommons.isRegisteredScope(SessionScoped.class));
            assertTrue(HaCdiCommons.getBeanInstances(bean).contains(instance));

            // A reload can also request a fresh instance on the next activation.
            assertTrue(ContextualReloadHelper.addToReloadSet(session, bean));
            session.associate(store);
            session.activate();
            try {
                assertTrue(session.isActive());
                assertNull(session.get(bean));
            } finally {
                session.deactivate();
                session.dissociate(store);
            }
        } finally {
            weld.shutdown();
        }
    }

    private static <T> T create(BoundSessionContext session, BeanManager manager, Bean<T> bean) {
        return session.get(bean, manager.createCreationalContext(bean));
    }
}
