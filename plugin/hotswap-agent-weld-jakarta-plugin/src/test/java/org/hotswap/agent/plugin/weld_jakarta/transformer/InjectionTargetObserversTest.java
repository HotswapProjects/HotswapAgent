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
package org.hotswap.agent.plugin.weld_jakarta.transformer;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;

import java.util.List;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.enterprise.inject.spi.Bean;
import jakarta.enterprise.inject.spi.Extension;
import jakarta.enterprise.inject.spi.InjectionTarget;
import jakarta.enterprise.inject.spi.ObserverMethod;
import jakarta.enterprise.inject.spi.ProcessInjectionPoint;
import jakarta.enterprise.inject.spi.ProcessInjectionTarget;

import org.hotswap.agent.util.ReflectionHelper;
import org.jboss.weld.Container;
import org.jboss.weld.bean.ManagedBean;
import org.jboss.weld.config.ConfigurationKey;
import org.jboss.weld.environment.se.Weld;
import org.jboss.weld.environment.se.WeldContainer;
import org.jboss.weld.manager.BeanManagerImpl;
import org.jboss.weld.util.reflection.Reflections;
import org.junit.Test;

/**
 * WildFly starts Weld with the optimized cleanup, which removes the observers of ProcessInjectionTarget.
 */
public class InjectionTargetObserversTest {

    @Test
    @SuppressWarnings("unchecked")
    public void onlyInjectionTargetObserversAreKept() {
        TestExtension extension = new TestExtension();
        Weld weld = new Weld("optimized").disableDiscovery().addBeanClass(TestBean.class).addExtension(extension)
                .property(ConfigurationKey.ALLOW_OPTIMIZED_CLEANUP.get(), true);
        try (WeldContainer container = weld.initialize()) {
            Container deployment = Container.instance(container.getId());
            BeanManagerImpl beanManager = deployment.beanDeploymentArchives().values().iterator().next();
            Bean<?> bean = beanManager.resolve(beanManager.getBeans(TestBean.class));
            InjectionTarget<TestBean> target = ((ManagedBean<TestBean>) bean).getInjectionTarget();
            int processed = extension.processed;

            beanManager.fireProcessInjectionTarget(beanManager.createAnnotatedType(TestBean.class), target);

            assertEquals("the extension processes the bean again", processed + 1, extension.processed);
            assertFalse("other observers are removed", hasObserver(beanManager, ProcessInjectionPoint.class));
        }
    }

    private static boolean hasObserver(BeanManagerImpl beanManager, Class<?> eventType) {
        List<?> observers = (List<?>) ReflectionHelper.get(beanManager, "observers");
        return observers.stream().anyMatch(o -> Reflections.getRawType(((ObserverMethod<?>) o).getObservedType()) == eventType);
    }

    @ApplicationScoped
    public static class TestBean {
    }

    public static class TestExtension implements Extension {

        private int processed;

        void processInjectionTarget(@Observes ProcessInjectionTarget<TestBean> event) {
            processed++;
        }

        void processInjectionPoint(@Observes ProcessInjectionPoint<TestBean, ?> event) {
        }
    }
}
