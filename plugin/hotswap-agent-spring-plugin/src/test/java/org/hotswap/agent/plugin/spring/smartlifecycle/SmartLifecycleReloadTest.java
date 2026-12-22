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
package org.hotswap.agent.plugin.spring.smartlifecycle;

import org.hotswap.agent.plugin.spring.BaseTestUtil;
import org.hotswap.agent.plugin.spring.ClassSwappingRule;
import org.hotswap.agent.plugin.spring.reload.SpringChangedAgent;
import org.hotswap.agent.plugin.spring.smartlifecyclebak.AtomicWorker;
import org.hotswap.agent.plugin.spring.smartlifecyclebak.EngineV2;
import org.hotswap.agent.plugin.spring.smartlifecyclebak.FailingFirstWorker;
import org.hotswap.agent.plugin.spring.smartlifecyclebak.FirstWorkerV2;
import org.hotswap.agent.plugin.spring.smartlifecyclebak.LockedWorker;
import org.hotswap.agent.plugin.spring.smartlifecyclebak.RenamedWorker;
import org.hotswap.agent.plugin.spring.smartlifecyclebak.WorkerConfigurationV2;
import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.support.DefaultListableBeanFactory;
import org.springframework.context.Lifecycle;
import org.springframework.context.support.AbstractApplicationContext;
import org.springframework.test.context.ContextConfiguration;
import org.springframework.test.context.junit4.SpringJUnit4ClassRunner;

import static java.util.Arrays.asList;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotSame;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

/**
 * Lifecycle beans that a reload creates again are stopped before they are destroyed and started after they are
 * created, as the context does at close and refresh (#775).
 */
@RunWith(SpringJUnit4ClassRunner.class)
// Register the beans directly. A component scan also schedules asynchronous scanner refreshes
// that can add the previous test's class to the next reload.
@ContextConfiguration(classes = {Engine.class, FirstWorker.class, SecondWorker.class, PlainWorker.class,
        WorkerConfiguration.class})
public class SmartLifecycleReloadTest {

    @Rule
    public ClassSwappingRule swappingRule = new ClassSwappingRule();

    @Autowired
    private AbstractApplicationContext applicationContext;

    private DefaultListableBeanFactory beanFactory;

    @Before
    public void before() {
        BaseTestUtil.configMaxReloadTimes();
        beanFactory = (DefaultListableBeanFactory) applicationContext.getBeanFactory();
        SpringChangedAgent.getInstance(beanFactory);
        swappingRule.setBeanFactory(beanFactory);
        // the state after refresh: the SmartLifecycle beans run, the plain Lifecycle bean does not
        if (!applicationContext.isRunning()) {
            applicationContext.start();
        }
        Lifecycle firstWorker = bean("firstWorker");
        if (!firstWorker.isRunning()) {
            firstWorker.start();
        }
        Lifecycle plainWorker = bean("plainWorker");
        if (plainWorker.isRunning()) {
            plainWorker.stop();
        }
        LifecycleEvents.clear();
    }

    @After
    public void after() {
        SpringChangedAgent.destroyBeanFactory(beanFactory);
    }

    @Test
    public void recreatedBeansAreStoppedAndStarted() throws Exception {
        AbstractWorker first = bean("firstWorker");
        AbstractWorker second = bean("secondWorker");
        Lifecycle plain = bean("plainWorker");
        assertTrue(first.isRunning());
        assertTrue(second.isRunning());

        swappingRule.swapClasses(Engine.class, EngineV2.class, 1);

        // stopped from the highest phase, before the bean they depend on is destroyed, started from the lowest
        assertEquals(asList("stop second", "stop first", "destroy engine", "start first", "start second"),
                LifecycleEvents.get());
        AbstractWorker newFirst = bean("firstWorker");
        AbstractWorker newSecond = bean("secondWorker");
        Lifecycle newPlain = bean("plainWorker");
        assertNotSame(first, newFirst);
        assertNotSame(second, newSecond);
        assertNotSame(plain, newPlain);
        assertFalse(first.isRunning());
        assertFalse(second.isRunning());
        assertTrue(newFirst.isRunning());
        assertTrue(newSecond.isRunning());
        // a Lifecycle bean that did not run is not started
        assertFalse(newPlain.isRunning());
        assertSame(bean("engine"), newFirst.getEngine());
        assertEquals("v2", newFirst.getEngine().version());
    }

    @Test
    public void changedLifecycleBeanIsRestarted() throws Exception {
        AbstractWorker first = bean("firstWorker");
        AbstractWorker second = bean("secondWorker");

        swappingRule.swapClasses(FirstWorker.class, FirstWorkerV2.class, 1);

        // the old instance runs the new code of its class when it is stopped
        assertEquals(asList("stop first v2", "start first v2"), LifecycleEvents.get());
        AbstractWorker newFirst = bean("firstWorker");
        assertNotSame(first, newFirst);
        assertFalse(first.isRunning());
        assertTrue(newFirst.isRunning());
        assertSame(second, bean("secondWorker"));
        assertTrue(second.isRunning());
    }

    @Test
    public void renamedRunningFieldDoesNotPreventStartup() throws Exception {
        checkReplacement(RenamedWorker.class);
    }

    @Test
    public void uninitializedRunningFieldDoesNotPreventStartup() throws Exception {
        checkReplacement(AtomicWorker.class);
    }

    @Test
    public void exceptionInStopDoesNotWaitForThePhaseTimeout() throws Exception {
        // The old instance has a null lock. The swapping rule waits 10 s, Spring 5 normally waits 30 s.
        checkReplacement(LockedWorker.class);
    }

    private void checkReplacement(Class<?> replacement) throws Exception {
        ConfiguredWorker original = bean("configuredWorker");
        assertTrue(original.isRunning());
        swappingRule.swapClasses(ConfiguredWorker.class, replacement, 1);
        ConfiguredWorker current = bean("configuredWorker");
        assertNotSame(original, current);
        assertTrue(current.isRunning());
        if (replacement == LockedWorker.class) {
            assertEquals(asList("stop configured", "start configured"), LifecycleEvents.get());
        }
        // Restore the state field while the context is still registered with SpringChangedAgent.
        swappingRule.swapClasses(ConfiguredWorker.class, ConfiguredWorker.class, 2);
        assertTrue(this.<ConfiguredWorker>bean("configuredWorker").isRunning());
    }

    @Test
    public void beanOfChangedConfigurationIsRestarted() throws Exception {
        ConfiguredWorker worker = bean("configuredWorker");
        assertTrue(worker.isRunning());

        // the bean definition is removed, Spring destroys the bean
        swappingRule.swapClasses(WorkerConfiguration.class, WorkerConfigurationV2.class, 1);

        assertEquals(asList("stop configured", "start configured v2"), LifecycleEvents.get());
        ConfiguredWorker newWorker = bean("configuredWorker");
        assertNotSame(worker, newWorker);
        assertFalse(worker.isRunning());
        assertTrue(newWorker.isRunning());

        // the other tests use the bean of the original configuration
        swappingRule.swapClasses(WorkerConfiguration.class, WorkerConfiguration.class, 2);
    }

    @Test
    public void runningLifecycleBeanIsRestarted() throws Exception {
        applicationContext.start();
        assertTrue(this.<Lifecycle>bean("plainWorker").isRunning());
        LifecycleEvents.clear();

        swappingRule.swapClasses(Engine.class, EngineV2.class, 1);

        assertEquals(asList("stop second", "stop first", "stop plain", "destroy engine",
                "start plain", "start first", "start second"), LifecycleEvents.get());
        assertTrue(this.<Lifecycle>bean("plainWorker").isRunning());
    }

    @Test
    public void stoppedBeanStaysStopped() throws Exception {
        this.<AbstractWorker>bean("firstWorker").stop();
        LifecycleEvents.clear();

        swappingRule.swapClasses(Engine.class, EngineV2.class, 1);

        assertEquals(asList("stop second", "destroy engine", "start second"), LifecycleEvents.get());
        assertFalse(this.<AbstractWorker>bean("firstWorker").isRunning());
        assertTrue(this.<AbstractWorker>bean("secondWorker").isRunning());
    }

    @Test
    public void notStartedWhenContextIsStopped() throws Exception {
        applicationContext.stop();
        LifecycleEvents.clear();

        swappingRule.swapClasses(Engine.class, EngineV2.class, 1);

        assertEquals(asList("destroy engine"), LifecycleEvents.get());
        AbstractWorker newFirst = bean("firstWorker");
        assertFalse(newFirst.isRunning());

        applicationContext.start();
        assertTrue(newFirst.isRunning());
        assertTrue(this.<AbstractWorker>bean("secondWorker").isRunning());
    }

    @Test
    public void beanIsStartedByThreadThatIsNotDaemon() throws Exception {
        swappingRule.swapClasses(Engine.class, EngineV2.class, 1);

        // as at the refresh of the context: the threads a bean creates in start() are not daemons
        assertFalse(this.<AbstractWorker>bean("firstWorker").isStartedByDaemon());
    }

    @Test
    public void beanThatFailedToStartIsStartedByNextReload() throws Exception {
        swappingRule.swapClasses(FirstWorker.class, FailingFirstWorker.class, 1);
        assertFalse(this.<AbstractWorker>bean("firstWorker").isRunning());
        LifecycleEvents.clear();

        swappingRule.swapClasses(FirstWorker.class, FirstWorker.class, 2);

        assertEquals(asList("start first"), LifecycleEvents.get());
        assertTrue(this.<AbstractWorker>bean("firstWorker").isRunning());
    }

    @Test
    public void failedStartIsNotRetriedWhileContextIsStopped() throws Exception {
        swappingRule.swapClasses(FirstWorker.class, FailingFirstWorker.class, 1);
        assertFalse(this.<AbstractWorker>bean("firstWorker").isRunning());
        applicationContext.stop();
        try {
            swappingRule.swapClasses(FirstWorker.class, FirstWorker.class, 2);
            assertFalse(applicationContext.isRunning());
            assertFalse(this.<AbstractWorker>bean("firstWorker").isRunning());
        } finally {
            applicationContext.start();
        }
    }

    @SuppressWarnings("unchecked")
    private <T> T bean(String beanName) {
        return (T) beanFactory.getSingleton(beanName);
    }
}
