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
package org.hotswap.agent.plugin.weld_jakarta.command;

import java.io.File;
import java.io.IOException;
import java.util.Collection;
import java.util.Map;
import java.util.Map.Entry;
import java.util.Set;

import jakarta.enterprise.inject.spi.Bean;
import jakarta.enterprise.inject.spi.CDI;

import org.hotswap.agent.logging.AgentLogger;
import org.hotswap.agent.plugin.weld_jakarta.WeldClassSignatureHelper;
import org.hotswap.agent.plugin.weld_jakarta.WeldJakartaPlugin;
import org.hotswap.agent.util.PluginManagerInvoker;
import org.hotswap.agent.util.ReflectionHelper;
import org.jboss.weld.Container;
import org.jboss.weld.bean.builtin.BeanManagerProxy;
import org.jboss.weld.bootstrap.spi.BeanDeploymentArchive;
import org.jboss.weld.bootstrap.spi.BeansXml;
import org.jboss.weld.manager.BeanManagerImpl;

/**
 * Handle definition and redefinition of bean classes in BeanManager. If the bean class already exists than, according reloading policy,
 * either bean instance re-injection or bean context reloading is processed.
 *
 * @author Vladimir Dvorak
 * @author alpapad@gmail.com
 */
public class BeanClassRefreshAgent {

    private static AgentLogger LOGGER = AgentLogger.getLogger(BeanClassRefreshAgent.class);

    /**
     * Flag for checking reload status. It is used in unit tests for waiting for reload finish.
     * Set flag to true in the unit test class and wait until the flag is false again.
     */
    public static boolean reloadFlag = false;

    private BeanDeploymentArchive deploymentArchive;

    private String archivePath;

    private boolean registered = false;

    /**
     * Register bean archive into BdaAgentRegistry and into WeldPlugin. Current classLoader is  set to
     * beanArchive classLoader.
     *
     * @param appClassLoader the class loader - container or application class loader.
     * @param beanArchive the bean archive to be registered
     * @param beanArchiveType the bean archive type
     */
    public static void registerArchive(ClassLoader appClassLoader, BeanDeploymentArchive beanArchive, String beanArchiveType) {
        BeansXml beansXml = beanArchive.getBeansXml();

        if (beansXml != null && beansXml.getUrl() != null && (beanArchiveType == null || "EXPLICIT".equals(beanArchiveType) || "IMPLICIT".equals(beanArchiveType))) {
            String archivePath = null;
            String beansXmlPath = beansXml.getUrl().getPath();
            if (beansXmlPath.endsWith("META-INF/beans.xml")) {
                archivePath = beansXmlPath.substring(0, beansXmlPath.length() - "META-INF/beans.xml".length());
            } else if (beansXmlPath.endsWith("WEB-INF/beans.xml")) {
                archivePath = beansXmlPath.substring(0, beansXmlPath.length() - "beans.xml".length()) + "classes";
            }
            if (archivePath.endsWith(".jar!/")) {
                archivePath = archivePath.substring(0, archivePath.length() - "!/".length());
            }

            BeanClassRefreshAgent bdaAgent = null;
            try {
                LOGGER.debug("BeanClassRefreshAgent registerArchive bdaId='{}' archivePath='{}'.", beanArchive.getId(), archivePath);
                // check that it is regular file
                // toString() is weird and solves HiearchicalUriException for URI like "file:./src/resources/file.txt".

                @SuppressWarnings("unused")
                File path = new File(archivePath);

                Class<?> registryClass = Class.forName(BdaAgentRegistry.class.getName(), true, appClassLoader);

                boolean contain = (boolean) ReflectionHelper.invoke(null, registryClass, "contains", new Class[] {String.class}, archivePath);

                if (!contain) {
                    bdaAgent = new BeanClassRefreshAgent(beanArchive, archivePath);
                    ReflectionHelper.invoke(null, registryClass, "put", new Class[] {String.class, BeanClassRefreshAgent.class}, archivePath, bdaAgent);
                    bdaAgent.register();
                }
            } catch (IllegalArgumentException e) {
                LOGGER.warning("Unable to watch BeanDeploymentArchive with id={}", beanArchive.getId());
            }
            catch (Exception e) {
                LOGGER.error("Register archive failed.", e.getMessage());
            }
        } else {
            // TODO:
        }
    }

    private void register() {
        if (!registered) {
            registered = true;
            PluginManagerInvoker.callPluginMethod(WeldJakartaPlugin.class, getClass().getClassLoader(),
                    "registerBeanDeplArchivePath", new Class[] { String.class }, new Object[] { archivePath });
        }
    }

    /**
     * Gets the collection of registered BeanDeploymentArchive(s)
     *
     * @return the instances
     */
    public static Collection<BeanClassRefreshAgent> getInstances() {
        return BdaAgentRegistry.values();
    }

    private BeanClassRefreshAgent(BeanDeploymentArchive deploymentArchive, String archivePath) {
        this.deploymentArchive = deploymentArchive;
        this.archivePath = archivePath;
    }

    /**
     * Gets the Bean deployment ID - bdaId.
     *
     * @return the bdaId
     */
    public String getBdaId() {
        return deploymentArchive.getId();
    }

    /**
     * Gets the archive path.
     *
     * @return the archive path
     */
    public String getArchivePath() {
        return archivePath;
    }

    /**
     * Gets the deployment archive.
     *
     * @return the deployment archive
     */
    public BeanDeploymentArchive getDeploymentArchive() {
        return deploymentArchive;
    }

    /**
     * Reload bean according strategy, reinject bean instances. Called from BeanClassRefreshCommand.
     *
     * @param classLoader the class loader
     * @param archivePath the archive path
     * @param beanClassName the bean class name
     * @param oldFullSignatures the old full signatures
     * @param oldSignatures the map of className to old signature
     * @param strReloadStrategy the str reload strategy
     * @throws IOException error working with classDefinition
     */
    public static void reloadBean(ClassLoader classLoader, String archivePath, String beanClassName, Map<String, String> oldFullSignatures,
            Map<String, String> oldSignatures, String strReloadStrategy) throws IOException {

        BeanClassRefreshAgent bdaAgent = BdaAgentRegistry.get(archivePath);

        if (bdaAgent == null) {
            LOGGER.error("Archive path '{}' is not associated with any BeanClassRefreshAgent", archivePath);
            return;
        }

        ClassLoader oldContextClassLoader = Thread.currentThread().getContextClassLoader();

        try {
            // BDA classLoader can be different then appClassLoader for Wildfly/EAR deployment,
            // therefore we use class loader from BdaAgent class which is classloader for BDA
            Class<?> beanClass = bdaAgent.getClass().getClassLoader().loadClass(beanClassName);

            BeanManagerImpl beanManager = getArchiveBeanManager(bdaAgent, resolveBeanManager(bdaAgent, oldContextClassLoader));
            if (beanManager == null) {
                LOGGER.error("Bean reloading failed. Unable to obtain BeanManager for archive '{}'", archivePath);
                return;
            }

            ClassLoader beanManagerClassLoader = beanManager.getClass().getClassLoader();
            Thread.currentThread().setContextClassLoader(beanManagerClassLoader);
            Class<?> bdaAgentClazz = Class.forName(BeanReloadExecutor.class.getName(), true, beanManagerClassLoader);
            Class<?> beanManagerImplClass = beanManagerClassLoader.loadClass(BeanManagerImpl.class.getName());

            // Execute reload in BeanManagerClassLoader since reloading creates weld classes used for bean redefinition
            // (like EnhancedAnnotatedType)
            ReflectionHelper.invoke(null, bdaAgentClazz, "reloadBean",
                    new Class[] {String.class, beanManagerImplClass, Class.class, Map.class, Map.class, String.class },
                    bdaAgent.getBdaId(), beanManager, beanClass, oldFullSignatures, oldSignatures, strReloadStrategy
            );

        } catch (Exception e) {
            LOGGER.error("Bean reloading failed.", e);
        } finally {
            reloadFlag = false;
            Thread.currentThread().setContextClassLoader(oldContextClassLoader);
        }
    }

    /**
     * Returns the bean manager of the archive. The one CDI.current() returns may belong to another archive of the
     * deployment. In an EAR on WildFly it does not see the beans of a WAR: a redefined bean would not be found there, and
     * would be defined again as a new one instead of being reloaded.
     */
    private static BeanManagerImpl getArchiveBeanManager(BeanClassRefreshAgent bdaAgent, BeanManagerImpl beanManager) {
        if (beanManager == null) {
            return null;
        }
        try {
            BeanManagerImpl archiveBeanManager = Container.instance(beanManager).beanDeploymentArchives()
                    .get(bdaAgent.getDeploymentArchive());
            if (archiveBeanManager != null) {
                return archiveBeanManager;
            }
        } catch (Exception | LinkageError e) {
            LOGGER.debug("Unable to get the bean manager of archive '{}'.", e, bdaAgent.getArchivePath());
        }
        return beanManager;
    }

    private static BeanManagerImpl resolveBeanManager(BeanClassRefreshAgent bdaAgent, ClassLoader previousCl) {
        ClassLoader bdaClassLoader = bdaAgent.getClass().getClassLoader();
        Thread.currentThread().setContextClassLoader(bdaClassLoader);

        try {
            Object bm = CDI.current().getBeanManager();
            if (bm instanceof BeanManagerImpl) {
                return ((BeanManagerImpl) bm).unwrap();
            }
            if (bm instanceof BeanManagerProxy) {
                return ((BeanManagerProxy) bm).unwrap();
            }
        } catch (Exception e) {
            LOGGER.debug("CDI.current() failed with TCCL '{}', trying Weld Container fallback.", e, bdaClassLoader);
        } finally {
            Thread.currentThread().setContextClassLoader(previousCl);
        }

        // Fallback to Weld Container to obtain BeanManagerImpl by BDA id
        Thread.currentThread().setContextClassLoader(bdaClassLoader);
        try {
            Class<?> containerClass = bdaClassLoader.loadClass("org.jboss.weld.Container");
            Object container = ReflectionHelper.invoke(null, containerClass, "instance", new Class[] {}, new Object[] {});
            if (container != null) {
                Object bm = ReflectionHelper.invoke(container, containerClass, "getBeanManager",
                        new Class[] {String.class}, bdaAgent.getBdaId());
                if (bm instanceof BeanManagerImpl) {
                    return (BeanManagerImpl) bm;
                }
                bm = ReflectionHelper.invoke(container, containerClass, "deploymentManager", new Class[] {}, new Object[] {});
                if (bm instanceof BeanManagerImpl) {
                    return (BeanManagerImpl) bm;
                }
            }
        } catch (Exception e) {
            LOGGER.debug("Weld Container fallback failed.", e);
        } finally {
            Thread.currentThread().setContextClassLoader(previousCl);
        }

        return null;
    }

    /**
     * Recreate proxy classes, Called from BeanClassRefreshCommand.
     *
     * @param classLoader the class loader
     * @param archivePath the bean archive path
     * @param registeredProxiedBeans the registered proxied beans
     * @param beanClassName the bean class name
     * @param oldSignatureForProxyCheck the old signature for proxy check
     * @throws IOException error working with classDefinition
     */
    @SuppressWarnings({ "unchecked", "rawtypes" })
    public static void recreateProxy(ClassLoader classLoader, String archivePath, Map registeredProxiedBeans, String beanClassName,
            String oldSignatureForProxyCheck) throws IOException {

        BeanClassRefreshAgent bdaAgent = BdaAgentRegistry.get(archivePath);

        if (bdaAgent == null) {
            LOGGER.error("Archive path '{}' is not associated with any BeanClassRefreshAgent", archivePath);
            return;
        }

        try {
            // BDA classLoader can be different then appClassLoader for Wildfly/EAR deployment
            // therefore we use class loader from BdaAgent class which is classloader for BDA
            Class<?> beanClass = bdaAgent.getClass().getClassLoader().loadClass(beanClassName);
            bdaAgent.doRecreateProxy(classLoader, registeredProxiedBeans, beanClass, oldSignatureForProxyCheck);
        } catch (ClassNotFoundException e) {
            LOGGER.error("Bean class not found.", e);
        }
    }

    private void doRecreateProxy(ClassLoader classLoader, Map<Object, Object> registeredProxiedBeans, Class<?> beanClass, String oldClassSignature) {
        if (oldClassSignature != null && registeredProxiedBeans != null) {
            String newClassSignature = WeldClassSignatureHelper.getSignatureForProxyClass(beanClass);
            if (newClassSignature != null && !newClassSignature.equals(oldClassSignature)) {
                synchronized (registeredProxiedBeans) {
                    if (!registeredProxiedBeans.isEmpty()) {
                        doRecreateProxy(classLoader, registeredProxiedBeans, beanClass);
                    }
                }
            }
        }
    }

    private void doRecreateProxy(ClassLoader classLoader, Map<Object, Object> registeredBeans, Class<?> proxyClass) {

        ClassLoader oldContextClassLoader = Thread.currentThread().getContextClassLoader();

        try {
            for (Entry<Object, Object> entry : registeredBeans.entrySet()) {
                Bean<?> bean = (Bean<?>) entry.getKey();

                if (bean != null && bean.getTypes().contains(proxyClass)) {
                    Thread.currentThread().setContextClassLoader(bean.getBeanClass().getClassLoader());
                    LOGGER.info("Recreate proxyClass '{}' for bean class '{}'.", proxyClass.getName(), bean.getClass());
                    regenerateProxyClass(classLoader.loadClass("org.jboss.weld.bean.proxy.ProxyFactory"), entry.getValue());
                }
            }
        } catch (Exception e) {
            LOGGER.error("recreateProxyFactory() exception {}.", e, e.getMessage());
        } finally {
            Thread.currentThread().setContextClassLoader(oldContextClassLoader);
        }
    }

    /**
     * Weld can be loaded by another class loader than this class (on WildFly by its own module), which has its own copy of
     * the delegate. The regeneration has to be started in the copy that the proxy factory uses.
     */
    private static void regenerateProxyClass(Class<?> proxyFactoryClass, Object proxyFactory) throws ClassNotFoundException {
        Class<?> delegateClass = Class.forName(ProxyClassLoadingDelegate.class.getName(), true, proxyFactoryClass.getClassLoader());
        ReflectionHelper.invoke(null, delegateClass, "beginProxyRegeneration", new Class[] {});
        try {
            ReflectionHelper.invoke(proxyFactory, proxyFactoryClass, "getProxyClass", new Class[] {});
        } finally {
            ReflectionHelper.invoke(null, delegateClass, "endProxyRegeneration", new Class[] {});
        }
    }

}
