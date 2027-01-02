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
import java.util.List;
import java.util.Map;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.context.SessionScoped;
import jakarta.enterprise.context.spi.Context;
import jakarta.enterprise.inject.spi.Bean;
import jakarta.enterprise.inject.spi.BeanManager;
import org.hotswap.agent.plugin.cdi.HaCdiCommons;
import org.hotswap.agent.plugin.weld_jakarta.beans.ContextualReloadHelper;
import org.jboss.weld.context.bound.BoundSessionContext;
import org.jboss.weld.environment.se.Weld;
import org.jboss.weld.environment.se.WeldContainer;
import org.jboss.weld.util.ForwardingContext;
import org.junit.Test;

import static org.junit.Assert.*;

public class WeldContextTest {
    @SessionScoped
    public static class EqualBean implements Serializable {
        private static final long serialVersionUID = 1L;

        @Override public int hashCode() { return 1; }
        @Override public boolean equals(Object other) { return other instanceof EqualBean; }
    }

    @SessionScoped
    public static class UnsafeBean implements Serializable {
        private static final long serialVersionUID = 1L;

        @Override public int hashCode() { throw new AssertionError("Unexpected hashCode call"); }
        @Override public boolean equals(Object other) { throw new AssertionError("Unexpected equals call"); }
    }

    @Test
    public void tracksEachSessionByIdentityOutsideAnActiveRequest() {
        Weld weld = new Weld().disableDiscovery().addBeanClass(EqualBean.class).addBeanClass(UnsafeBean.class);
        WeldContainer container = weld.initialize();
        try {
            BoundSessionContext session = container.select(BoundSessionContext.class).get();
            BeanManager manager = container.getBeanManager();
            Bean<?> unsafe = manager.resolve(manager.getBeans(UnsafeBean.class));
            Object instance = inNewSession(session, manager, unsafe);
            assertTrue(HaCdiCommons.getBeanInstances(unsafe).stream().anyMatch(value -> value == instance));

            Bean<?> bean = manager.resolve(manager.getBeans(EqualBean.class));
            Object first = inNewSession(session, manager, bean);
            Object second = inNewSession(session, manager, bean);
            assertNotSame(first, second);
            assertTrue(HaCdiCommons.isRegisteredScope(SessionScoped.class));
            assertFalse(ContextualReloadHelper.addToReloadSet(session, bean));
            List<Object> tracked = HaCdiCommons.getBeanInstances(bean);
            assertEquals(1, tracked.stream().filter(value -> value == first).count());
            assertEquals(1, tracked.stream().filter(value -> value == second).count());
        } finally {
            weld.shutdown();
        }
    }

    @Test
    public void sharedAndNonAlterableContextsFallBackToReinjection() {
        Weld weld = new Weld().disableDiscovery().addBeanClass(EqualBean.class);
        WeldContainer container = weld.initialize();
        try {
            BeanManager manager = container.getBeanManager();
            Context application = manager.getContext(ApplicationScoped.class);
            Bean<?> bean = manager.resolve(manager.getBeans(EqualBean.class));
            assertFalse(ContextualReloadHelper.addToReloadSet(application, bean));

            // Like Weld's passivating wrapper for a custom Context, this has no destroy method.
            Context wrapper = new ForwardingContext() {
                @Override
                protected Context delegate() {
                    return application;
                }
            };
            assertFalse(ContextualReloadHelper.addToReloadSet(wrapper, bean));
            assertTrue(wrapper.isActive());
        } finally {
            weld.shutdown();
        }
    }

    private static <T> T inNewSession(BoundSessionContext session, BeanManager manager, Bean<T> bean) {
        Map<String, Object> store = new HashMap<>();
        session.associate(store);
        session.activate();
        try {
            T instance = session.get(bean, manager.createCreationalContext(bean));
            assertNotNull(instance);
            assertSame(instance, session.get(bean));
            return instance;
        } finally {
            session.deactivate();
            session.dissociate(store);
        }
    }
}
