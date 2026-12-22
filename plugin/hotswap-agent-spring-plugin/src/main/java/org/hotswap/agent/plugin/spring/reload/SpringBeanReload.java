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
package org.hotswap.agent.plugin.spring.reload;

import org.hotswap.agent.logging.AgentLogger;
import org.hotswap.agent.plugin.spring.core.*;
import org.hotswap.agent.plugin.spring.files.MessageSourceReload;
import org.hotswap.agent.plugin.spring.files.PropertyReload;
import org.hotswap.agent.plugin.spring.files.XmlBeanDefinitionScannerAgent;
import org.hotswap.agent.plugin.spring.getbean.ProxyReplacer;
import org.hotswap.agent.plugin.spring.listener.SpringEventSource;
import org.hotswap.agent.plugin.spring.transformers.api.BeanFactoryLifecycle;
import org.hotswap.agent.plugin.spring.utils.ResourceUtils;
import org.hotswap.agent.util.AnnotationHelper;
import org.hotswap.agent.util.spring.util.ClassUtils;
import org.hotswap.agent.util.spring.util.ObjectUtils;
import org.springframework.beans.PropertyValue;
import org.springframework.beans.factory.NoSuchBeanDefinitionException;
import org.springframework.beans.factory.annotation.AnnotatedGenericBeanDefinition;
import org.springframework.beans.factory.config.*;
import org.springframework.beans.factory.support.*;
import org.springframework.context.annotation.AnnotationBeanNameGenerator;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.net.URL;
import java.util.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

import static org.hotswap.agent.plugin.spring.utils.RegistryUtils.maybeRegistryToBeanFactory;

/**
 * Reload spring beans.
 */
public class SpringBeanReload {
    private static final AgentLogger LOGGER = AgentLogger.getLogger(SpringBeanReload.class);

    DefaultListableBeanFactory beanFactory;

    private final Object contextLock = new Object();
    private SpringBeanReloadContext reloadContext = new SpringBeanReloadContext();

    private final BeanNameGenerator beanNameGenerator;
    private final BeanFactoryAssistant beanFactoryAssistant;
    private final LifecycleReload lifecycleReload;

    private Class<?> repositoryClass;
    private Class<?> localContainerEntityManagerFactoryBeanClass;

    public SpringBeanReload(DefaultListableBeanFactory beanFactory) {
        this.beanFactoryAssistant = new BeanFactoryAssistant(beanFactory);
        this.lifecycleReload = beanFactoryAssistant.getLifecycleReload();
        beanNameGenerator = new AnnotationBeanNameGenerator();
        this.beanFactory = beanFactory;
        try {
            this.repositoryClass = Class.forName("org.springframework.data.repository.Repository");
        } catch (Exception e) {
            // Spring data not available
        }
        try {
            this.localContainerEntityManagerFactoryBeanClass = Class
                    .forName("org.springframework.orm.jpa.LocalContainerEntityManagerFactoryBean");
        } catch (Exception e) {
            // Spring JPA not available
        }
    }

    public void addClass(Class clazz) {
        if (clazz == null) {
            return;
        }
        String simpleName = clazz.getSimpleName();
        String userClassSimpleName = ClassUtils.getUserClass(clazz).getSimpleName();
        boolean sameClass = simpleName.equals(userClassSimpleName);
        boolean entity = AnnotationHelper.hasAnnotation(clazz, "jakarta.persistence.Entity");
        boolean repository = isSpringDataRepository(clazz);
        synchronized (contextLock) {
            if (entity) {
                LOGGER.debug("Adding new entity '{}' ", clazz.getName());
                reloadContext.newEntities.add(clazz);
            } else if (reloadContext.classes.add(clazz)) {
                if (sameClass) {
                    LOGGER.debug("try to add changed class '{}' into {}", clazz.getName(), ObjectUtils.identityToString(beanFactory));
                } else {
                    LOGGER.debug("try to add changed class '{}({})' into {}", clazz.getName(), userClassSimpleName, ObjectUtils.identityToString(beanFactory));
                }
            } else {
                if (sameClass) {
                    LOGGER.debug("try to add changed class '{}' into {}, but it is exist", clazz.getName(), ObjectUtils.identityToString(beanFactory));
                } else {
                    LOGGER.debug("try to add changed class '{}({})' into {}, but it is exist", clazz.getName(), userClassSimpleName, ObjectUtils.identityToString(beanFactory));
                }
            }
            if (repository) {
                LOGGER.debug("Registering new Spring Data repository '{}' ", clazz.getName());
                reloadContext.newRepositories.add(clazz);
            }
        }
    }

    private boolean isSpringDataRepository(Class<?> clazz) {
        return repositoryClass != null && repositoryClass.isAssignableFrom(clazz);
    }

    public void addProperty(URL property) {
        if (property == null) {
            return;
        }
        synchronized (contextLock) {
            if (reloadContext.properties.add(property)) {
                LOGGER.info("try to add changed property '{}' into {}", property, ObjectUtils.identityToString(beanFactory));
            } else {
                LOGGER.debug("try to add changed property '{}' into {}", property, ObjectUtils.identityToString(beanFactory));
            }
        }
    }

    public void addYaml(URL property) {
        if (property == null) {
            return;
        }
        synchronized (contextLock) {
            if (reloadContext.yamls.add(property)) {
                LOGGER.info("try to add changed yaml '{}' into {}", property, ObjectUtils.identityToString(beanFactory));
            } else {
                LOGGER.debug("try to add changed yaml '{}' into {}, but exist", property, ObjectUtils.identityToString(beanFactory));
            }
        }
    }

    public void addScanNewBean(BeanDefinitionRegistry registry, BeanDefinitionHolder beanDefinitionHolder) {
        if (beanDefinitionHolder == null) {
            return;
        }
        DefaultListableBeanFactory defaultListableBeanFactory = maybeRegistryToBeanFactory(registry);
        if (defaultListableBeanFactory != null && defaultListableBeanFactory.equals(beanFactory)) {
            synchronized (contextLock) {
                reloadContext.newScanBeanDefinitions.add(beanDefinitionHolder);
                LOGGER.info("add new spring bean '{}' into {}", beanDefinitionHolder.getBeanName(), ObjectUtils.identityToString(beanFactory));
                return;
            }
        }
        LOGGER.debug("'{}' is not '{}' or the newBean is exist, ignore it", registry, defaultListableBeanFactory);
    }

    public void addXml(URL xml) {
        if (xml == null) {
            return;
        }
        if (!XmlBeanDefinitionScannerAgent.isBeanDefinitionXml(beanFactory, xml)) {
            LOGGER.debug("xml '{}' is not a bean definition file of {}, ignore it", xml,
                    ObjectUtils.identityToString(beanFactory));
            return;
        }
        synchronized (contextLock) {
            if (reloadContext.xmls.add(xml)) {
                LOGGER.info("try to add xml '{}' into {}", xml, ObjectUtils.identityToString(beanFactory));
            } else {
                LOGGER.debug("try to add xml '{}' into {}", xml, ObjectUtils.identityToString(beanFactory));
            }
        }
    }

    public void addChangedBeanNames(String[] beanNames) {
        if (beanNames == null) {
            return;
        }
        synchronized (contextLock) {
            if (reloadContext.changedBeanNames.addAll(Arrays.asList(beanNames))) {
                LOGGER.debug("try to add changed beanNames '{}' into {}", Arrays.asList(beanNames), ObjectUtils.identityToString(beanFactory));
            } else {
                LOGGER.trace("try to add changed beanNames '{}' into {}, but exist", Arrays.asList(beanNames), ObjectUtils.identityToString(beanFactory));
            }
        }
    }

    public void collectPlaceHolderProperties() {
        String[] beanNames = beanFactory.getBeanDefinitionNames();
        for (String beanName : beanNames) {
            BeanDefinition beanDefinition = beanFactory.getBeanDefinition(beanName);
            doCollectPlaceHolderProperties(beanName, beanDefinition);
        }
    }

    private void doCollectPlaceHolderProperties(String beanName, BeanDefinition beanDefinition) {
        if (beanDefinition.getPropertyValues() != null) {
            for (PropertyValue pv : beanDefinition.getPropertyValues().getPropertyValues()) {
                String resourcePath = getPlaceHolderBeanResource(pv.getValue(), beanName, beanDefinition);
                if (resourcePath != null) {
                    beanFactoryAssistant.placeHolderXmlMapping.put(beanName, resourcePath);
                    return;
                }
            }
        }
        if (beanDefinition.getConstructorArgumentValues().isEmpty()) {
            return;
        }
        for (ConstructorArgumentValues.ValueHolder valueHolder : beanDefinition.getConstructorArgumentValues().getIndexedArgumentValues().values()) {
            String resourcePath = getPlaceHolderBeanResource(valueHolder.getValue(), beanName, beanDefinition);
            if (resourcePath != null) {
                beanFactoryAssistant.placeHolderXmlMapping.put(beanName, resourcePath);
                return;
            }
        }
        for (ConstructorArgumentValues.ValueHolder valueHolder : beanDefinition.getConstructorArgumentValues().getGenericArgumentValues()) {
            String resourcePath = getPlaceHolderBeanResource(valueHolder.getValue(), beanName, beanDefinition);
            if (resourcePath != null) {
                beanFactoryAssistant.placeHolderXmlMapping.put(beanName, resourcePath);
                return;
            }
        }
    }

    private String getPlaceHolderBeanResource(Object object, String beanName, BeanDefinition beanDefinition) {
        if (!isPlaceHolderBean(object)) {
            return null;
        }
        if (beanDefinition instanceof AbstractBeanDefinition) {
            return ResourceUtils.getPath(((AbstractBeanDefinition) beanDefinition).getResource());
        }
        return null;
    }

    private boolean isPlaceHolderBean(Object v) {
        String value = null;
        if (v instanceof TypedStringValue) {
            value = ((TypedStringValue) v).getValue();
        } else if (v instanceof String) {
            value = (String) v;
        }
        if (value == null) {
            return false;
        }
        if (value.startsWith(PlaceholderConfigurerSupport.DEFAULT_PLACEHOLDER_PREFIX) &&
                value.endsWith(PlaceholderConfigurerSupport.DEFAULT_PLACEHOLDER_SUFFIX)) {
            return true;
        }
        return false;
    }

    public boolean reload(long changeTimeStamps) {
        if (!checkHasChange()) {
            // every registered bean factory is asked to reload, most of them usually have nothing to do
            LOGGER.debug("no change, ignore reloading '{}'", ObjectUtils.identityToString(beanFactory));
            return false;
        }
        boolean allowBeanDefinitionOverriding = BeanFactoryProcessor.isAllowBeanDefinitionOverriding(beanFactory);
        long now = System.currentTimeMillis();
        boolean completed = false;
        ClassLoader origContextClassLoader = null;
        try {
            origContextClassLoader = ClassUtils.overrideThreadContextClassLoader(beanFactory.getBeanClassLoader());
            beanFactoryAssistant.setReload(true);
            lifecycleReload.begin();
            LOGGER.debug("##### start reloading '{}' with timestamp '{}'", ObjectUtils.identityToString(beanFactory), changeTimeStamps);
            LOGGER.trace("SpringReload:{},  beanFactory:{}", this, beanFactory);
            BeanFactoryProcessor.setAllowBeanDefinitionOverriding(beanFactory, true);
            boolean first = true;
            do {
                doReload(first);
                first = false;
            } while (checkHasChange() && printReloadLog());

            completed = true;
            return true;
        } finally {
            lifecycleReload.end(completed);
            ClassUtils.overrideThreadContextClassLoader(origContextClassLoader);
            beanFactoryAssistant.increaseReloadTimes();
            BeanFactoryProcessor.setAllowBeanDefinitionOverriding(beanFactory, allowBeanDefinitionOverriding);
            LOGGER.debug("##### [{}th] finish reloading '{}', it cost {}ms", beanFactoryAssistant.getReloadTimes(),
                    ObjectUtils.identityToString(beanFactory), System.currentTimeMillis() - now);
        }
    }

    private void doReload(boolean first) {
        // when there are changes, it will rerun the while loop
        SpringBeanReloadContext context;

        synchronized (contextLock) {
            context = reloadContext;
            reloadContext = new SpringBeanReloadContext();
        }

        filterSpringClasses(context);
        lifecycleReload.classesChanged(context.classes);

        if (first && !context.hasChange(beanFactory)) {
            LOGGER.info("no change, ignore reloading '{}'", ObjectUtils.identityToString(beanFactory));
            return;
        }

        // 1. clear cache
        clearSpringCache();
        // 2. properties reload
        boolean propertiesChanged = refreshProperties(context);
        // 3. reload xmls: the beans will be destroyed
        reloadXmlBeanDefinitions(context, propertiesChanged);
        // 4. add changed classes and changed beans into recreate beans
        refreshChangedClassesAndBeans(context);

        processNewEntities(context);
        processNewRepositories(context);

        Set<String> newBeanNames = new HashSet<>();
        for (BeanDefinitionHolder beanDefinitionHolder : context.newScanBeanDefinitions) {
            newBeanNames.add(beanDefinitionHolder.getBeanName());
        }
        // 5. load new beans from scanning. The newBeanNames is used to print the suitable log.
        refreshNewBean(context);
        // 6. destroy bean including factory bean
        destroyBeans(context);

        // rerun the while loop if it has changes
//        if (checkHasChange() && printReloadLog()) {
//            return;
//        }

        //beanDefinition enhanced: BeanFactoryPostProcessor
        ProxyReplacer.clearAllProxies();

        // 7. invoke the Bean lifecycle steps
        // 7.1 invoke BeanFactoryPostProcessor
        invokeBeanFactoryPostProcessors(beanFactory);
        // post processors may have changed bean definitions in place, e.g. resolved placeholders
        BeanFactoryProcessor.clearMergedBeanDefinitions(beanFactory);
        addBeanPostProcessors(beanFactory);
        // 7.2 process @Value and @Autowired of singleton beans excluding destroyed beans
        processAutowiredAnnotationBeans();
        // 7.3 process @Configuration
        processConfigBeanDefinitions();

        // 8. skip the while loop if no change
//        if (!checkHasChange()) {
            // 9 invoke getBean to instantiate singleton beans
            preInstantiateSingleton();
            // 9.1 register @EventListener methods of the recreated and new beans
            Set<String> listenerBeanNames = new HashSet<>(context.processedBeans);
            listenerBeanNames.addAll(newBeanNames);
            EventListenerReload.reloadEventListeners(beanFactory, listenerBeanNames);
            // 10 reset mvc initialized, it will update the mapping of url and handler
            refreshRequestMapping();
            // 10.1 the transaction manager may have been created again
            ResetTransactionAttributeCaches.resetTransactionManagerCache(beanFactory);
            // 11 clear all process cache
            clearLocalCache();
//        }
        LOGGER.reload("Spring beans of '{}' reloaded, recreated: {}, new: {}", ObjectUtils.identityToString(beanFactory),
                new TreeSet<>(context.processedBeans), new TreeSet<>(newBeanNames));
    }

    private void filterSpringClasses(SpringBeanReloadContext context) {
        // check the classes is bean of spring, if not remove it
        if (!context.classes.isEmpty()) {
            Iterator<Class<?>> iterator = context.classes.iterator();
            while (iterator.hasNext()) {
                Class<?> clazz = iterator.next();
                String[] names = beanFactory.getBeanNamesForType(clazz);
                boolean repository = isSpringDataRepository(clazz);

                // if the class is not spring bean or Factory Class, remove it
                if ((names == null || names.length == 0) && !isFactoryMethod(clazz) && !repository) {
                    LOGGER.trace("the class '{}' is not spring bean or factory class", clazz.getName());
                    iterator.remove();

                    // The class might still be cached if it was created using createBean
                    if (ResetBeanPostProcessorCaches.isCached(clazz, beanFactory)) {
                        clearSpringCache();
                    }
                } else {
                    LOGGER.debug("the class '{}' is spring bean or factory class", clazz.getName());
                }
            }
        }
    }

    private boolean isFactoryMethod(Class<?> clazz) {
        for (String beanName : beanFactory.getBeanDefinitionNames()) {
            BeanDefinition beanDefinition = beanFactory.getBeanDefinition(beanName);
            if (beanDefinition.getFactoryMethodName() != null && beanDefinition.getBeanClassName() != null &&
                    clazz.getName().equals(beanDefinition.getBeanClassName())) {
                return true;
            }
        }
        return false;
    }

    private boolean printReloadLog() {
        LOGGER.debug("the class or the file at '{}' has changes, rerun the while loop.{}", ObjectUtils.identityToString(beanFactory), this);
        return true;
    }

    private boolean checkHasChange() {
        synchronized (contextLock) {
            return reloadContext.hasChange(beanFactory);
        }
    }

    private boolean refreshProperties(SpringBeanReloadContext context) {
        boolean propertiesChanged = false;
        if (!context.properties.isEmpty()) {
            context.beansToProcess.addAll(beanFactoryAssistant.placeHolderXmlMapping.keySet());
            // the changed file may be a message bundle, e.g. messages_en.properties
            MessageSourceReload.clearCaches(beanFactory);
            // clear properties
            context.properties.clear();
            propertiesChanged = true;
        }
        if (!context.yamls.isEmpty()) {
            // clear
            context.yamls.clear();
            propertiesChanged = true;
        }
        if (propertiesChanged) {
            LOGGER.reload("the properties of '{}' is changed", ObjectUtils.identityToString(beanFactory));
            PropertyReload.reloadPropertySource(beanFactory);
            context.beansToProcess.addAll(PropertyReload.getContainValueAnnotationBeans(beanFactory));
            return true;
        }
        return false;
    }

    private void reloadXmlBeanDefinitions(SpringBeanReloadContext context, boolean propertiesChanged) {
        Set<String> result = XmlBeanDefinitionScannerAgent.reloadXmlsAndGetBean(beanFactory, propertiesChanged,
                beanFactoryAssistant.placeHolderXmlMapping, context.beansToProcess, context.xmls);
        context.processedBeans.addAll(result);
    }

    private void refreshChangedClassesAndBeans(SpringBeanReloadContext context) {
        LOGGER.debug("refresh changed classes and beans of {}, classes:{}, changedBeans:{}",
                ObjectUtils.identityToString(beanFactory), context.classes, context.changedBeanNames);
        Set<String> configurationBeansToReload = new HashSet<>();
        // we should refresh changed classes before refresh changed beans.
        // after refresh class, maybe we will add some changed beans into changedBeanNames
        // 1. refresh changed classes
        refreshChangedClass(context, configurationBeansToReload::addAll);
        // 2. refresh changed beans
        refreshChangedBeans(context, configurationBeansToReload::addAll);
        // 3 when the bean is factory bean, it should be recreated.
        resetConfigurationBeanDefinition(configurationBeansToReload);
        LOGGER.trace("clear class cache of {}", ObjectUtils.identityToString(beanFactory));
    }

    private void refreshChangedClass(SpringBeanReloadContext context, Consumer<List<String>> reloadBeans) {
        for (Class clazz : context.classes) {
            context.destroyClasses.add(ClassUtils.getUserClass(clazz).getName());
            String[] names = beanFactory.getBeanNamesForType(clazz);
            if (names != null && names.length > 0) {
                LOGGER.trace("the bean of class {} has the bean names {}", clazz.getName(), Arrays.asList(names));
                context.beansToProcess.addAll(Arrays.asList(names));
                // 3.1 when the bean is @Configuration, it should be recreated.
                reloadBeans.accept(reloadAnnotatedBeanDefinitions(clazz, names));
                // notify the class is changed
                SpringEventSource.INSTANCE.fireEvent(new ClassChangeEvent(clazz, beanFactory));
            } else {
                LOGGER.debug("the bean of class {} not found", clazz.getName());
            }
        }
    }

    private void refreshChangedBeans(SpringBeanReloadContext context, Consumer<List<String>> reloadBeans) {
        for (String beanName : context.changedBeanNames) {
            context.beansToProcess.add(beanName);
            // maybe this bean is not exist, or it belongs to other beanFactory
            if (!beanFactory.containsBeanDefinition(beanName)) {
                continue;
            }
            BeanDefinition beanDefinition = beanFactory.getBeanDefinition(beanName);
            if (beanDefinition instanceof AbstractBeanDefinition) {
                AbstractBeanDefinition abstractBeanDefinition = (AbstractBeanDefinition) beanDefinition;
                if (abstractBeanDefinition.hasBeanClass()) {
                    Class<?> clazz = abstractBeanDefinition.getBeanClass();
                    reloadBeans.accept(reloadAnnotatedBeanDefinitions(clazz, new String[]{beanName}));
                }
            }
        }
    }

    private static final String SCOPED_TARGET_NAME_PREFIX = "scopedTarget.";

    private void resetConfigurationBeanDefinition(Set<String> configurationBeansToReload) {
        List<String> beanNames = new ArrayList<>();
        for (String beanName : beanFactory.getBeanDefinitionNames()) {
            String factoryBeanName = beanFactory.getBeanDefinition(beanName).getFactoryBeanName();
            if (factoryBeanName != null && configurationBeansToReload.contains(factoryBeanName)) {
                LOGGER.debug("the bean '{}' will be recreating because the factory bean '{}' is changed", beanName, factoryBeanName);
                beanNames.add(beanName);
            }
        }
        // stop the beans all together, before Spring destroys them one by one with their bean definitions
        lifecycleReload.stop(beanNames);
        for (String beanName : beanNames) {
            if (!beanFactory.containsBeanDefinition(beanName)) {
                // already removed, e.g. a scoped proxy
                continue;
            }
            beanFactory.removeBeanDefinition(beanName);
            removeScopedProxyDefinition(beanName);
        }
    }

    /**
     * A scoped proxy @Bean (e.g. @SessionScope) is registered as "scopedTarget.name" with the factory method and as
     * "name" for the proxy. If only the target is removed, the proxy definition stays and the @Configuration class is
     * not processed for this @Bean again, so "scopedTarget.name" is missing. Remove the proxy too.
     */
    private void removeScopedProxyDefinition(String targetBeanName) {
        // ScopedProxyUtils.TARGET_NAME_PREFIX, spring-aop is not a dependency of the plugin
        if (!targetBeanName.startsWith(SCOPED_TARGET_NAME_PREFIX)) {
            return;
        }
        String proxyBeanName = targetBeanName.substring(SCOPED_TARGET_NAME_PREFIX.length());
        if (!beanFactory.containsBeanDefinition(proxyBeanName)) {
            return;
        }
        BeanDefinition proxyDefinition = beanFactory.getBeanDefinition(proxyBeanName);
        PropertyValue targetBeanNameValue = proxyDefinition.getPropertyValues().getPropertyValue("targetBeanName");
        if (targetBeanNameValue != null && targetBeanName.equals(targetBeanNameValue.getValue())) {
            LOGGER.debug("the scoped proxy '{}' of bean '{}' will be recreated too", proxyBeanName, targetBeanName);
            beanFactory.removeBeanDefinition(proxyBeanName);
        }
    }

    private void refreshNewBean(SpringBeanReloadContext context) {
        for (BeanDefinitionHolder beanDefinitionHolder : context.newScanBeanDefinitions) {
            BeanDefinitionReaderUtils.registerBeanDefinition(beanDefinitionHolder, beanFactory);
            LOGGER.debug("Register new bean from scanning: {}", beanDefinitionHolder.getBeanName());
        }
        context.newScanBeanDefinitions.clear();
    }

    private void preInstantiateSingleton() {
        LOGGER.debug("preInstantiateSingleton of {}", ObjectUtils.identityToString(beanFactory));
        for (String beanName : beanFactory.getBeanDefinitionNames()) {
            BeanDefinition beanDefinition = null;
            try {
                beanDefinition = beanFactory.getBeanDefinition(beanName);
            } catch (NoSuchBeanDefinitionException e) {
                LOGGER.debug("bean not found: " + beanName);
                continue;
            }
            if (!beanDefinition.isAbstract() && beanDefinition.isSingleton()) {
                try {
                    beanFactory.getBean(beanName);
                } catch (Exception e) {
                    LOGGER.error("Failed to get bean: " + beanName, e);
                }
            }
        }
    }

    private void refreshRequestMapping() {
        // reset mvc initialized, it will update the mapping of url and handler
        LOGGER.debug("refreshRequestMapping of {}", ObjectUtils.identityToString(beanFactory));
        ResetRequestMappingCaches.reset(beanFactory);
    }

    private void processAutowiredAnnotationBeans() {
        LOGGER.debug("process @Value and @Autowired of singleton beans of {}", ObjectUtils.identityToString(beanFactory));
        AutowiredAnnotationProcessor.processSingletonBeanInjection(beanFactory);
    }

    private void processConfigBeanDefinitions() {
        LOGGER.debug("process @Configuration of {}", ObjectUtils.identityToString(beanFactory));
        ConfigurationClassPostProcessorEnhance.getInstance(beanFactory).postProcess(beanFactory);
    }

    private void processNewRepositories(SpringBeanReloadContext context) {
        if (!context.newRepositories.isEmpty()) {
            ReloadRepositories.reloadAllRepositories();
        }
    }

    private void processNewEntities(SpringBeanReloadContext context) {
        if (context.newEntities.isEmpty()) {
            return;
        }
        if (localContainerEntityManagerFactoryBeanClass == null) {
            LOGGER.debug("Skipping entity rescan because LocalContainerEntityManagerFactoryBean is not available");
            context.newEntities.clear();
            return;
        }
        context.newEntities.clear();

        Object localContainerEntityManagerFactoryBean = null;
        try {
            localContainerEntityManagerFactoryBean = beanFactory
                    .getBean(localContainerEntityManagerFactoryBeanClass);
        } catch (Exception e) {
            LOGGER.debug("Skipping entity rescan because LocalContainerEntityManagerFactoryBean bean is not available: {}",
                    e.getMessage());
        }
        ScanNewEntities.scanNewEntities(localContainerEntityManagerFactoryBean);
    }

    private void clearSpringCache() {
        // spring won't rebuild dependency map if injectionMetadataCache is not cleared
        // which lead to singletons depend on beans in xml won't be destroy and recreate, may be a spring bug?
        ResetSpringStaticCaches.reset();
        ResetBeanPostProcessorCaches.reset(beanFactory);
        ResetTransactionAttributeCaches.reset(beanFactory);
        ResetBeanFactoryPostProcessorCaches.reset(beanFactory);
        ProxyReplacer.clearAllProxies();
        // fixme temperately disable it
//        ResetBeanFactoryCaches.reset(beanFactory);
        ConfigurationClassPostProcessorEnhance.getInstance(beanFactory).resetConfigurationClassPostProcessor(beanFactory);
        ResetAnnotationCache.resetAnnotationScanner(beanFactory);
        BeanFactoryProcessor.clearMergedBeanDefinitions(beanFactory);
    }

    private void clearLocalCache() {
        // beansToProcess.clear();
        if (beanFactory instanceof BeanFactoryLifecycle) {
            ((BeanFactoryLifecycle) beanFactory).hotswapAgent$clearDestroyBean();
        }
    }

    private List<String> reloadAnnotatedBeanDefinitions(Class clazz, String[] beanNames) {
        List<String> configurationBeansToReload = new ArrayList<>();
        Class realClass = ClassUtils.getUserClass(clazz);
        for (String beanName : beanNames) {
            if (beanName.startsWith("&")) {
                beanName = beanName.substring(1);
            }
            BeanDefinition beanDefinition = BeanFactoryProcessor.getBeanDefinition(beanFactory, beanName);
            if (AnnotationHelper.hasAnnotation(realClass, "org.springframework.context.annotation.Configuration")
                    && beanDefinition.getAttribute("org.springframework.context.annotation.ConfigurationClassPostProcessor.configurationClass") != null) {
                configurationBeansToReload.add(beanName);
                String generateBeanName = beanNameGenerator.generateBeanName(beanDefinition, beanFactory);
                // the beanName is not the same as generateBeanName, it should register a new bean definition and remove the old one.
                if (!beanName.equals(generateBeanName)) {
                    beanFactory.removeBeanDefinition(beanName);
                    BeanDefinition newBeanDefinition = new AnnotatedGenericBeanDefinition(realClass);
                    beanFactory.registerBeanDefinition(generateBeanName, newBeanDefinition);
                } else {
                    // remove the attribute, and it will recreate the bean
                    ((AbstractBeanDefinition) beanDefinition).setBeanClass(realClass);
                    beanDefinition.removeAttribute("org.springframework.context.annotation.ConfigurationClassPostProcessor.configurationClass");
                }
            }
        }
        return configurationBeansToReload;
    }

    private void destroyBeans(SpringBeanReloadContext context) {
        // stop the beans before any of them is destroyed, all together in the order of their phases
        lifecycleReload.stop(context.beansToProcess);
        for (String beanName : new ArrayList<>(context.beansToProcess)) {
            destroyBean(context, beanName);
        }
        // destroy factory bean
        for (String beanName : beanFactory.getBeanDefinitionNames()) {
            BeanDefinition beanDefinition = beanFactory.getBeanDefinition(beanName);
            if (isFactoryMethodAndNeedReload(context, beanName, beanDefinition)) {
                destroyBean(context, beanName);
            }
        }
    }

    private boolean isFactoryMethodAndNeedReload(SpringBeanReloadContext context, String beanName, BeanDefinition beanDefinition) {
        if (beanDefinition.getFactoryMethodName() == null) {
            return false;
        }
        if (beanDefinition.getBeanClassName() != null && context.destroyClasses.contains(beanDefinition.getBeanClassName())) {
            LOGGER.debug("the bean '{}' of factory class '{}' is changed", beanName,
                    beanDefinition.getBeanClassName());
            return true;
        } else if (beanDefinition.getFactoryBeanName() != null && context.processedBeans.contains(beanDefinition.getFactoryBeanName())) {
            LOGGER.debug("the bean '{}' of factory bean '{}' is changed", beanName,
                    beanDefinition.getFactoryBeanName());
            return true;
        }
        return false;
    }

    private void destroyBean(SpringBeanReloadContext context, String beanName) {
        // FactoryBean case
        if (beanName != null && beanName.startsWith("&") && !beanFactory.containsBeanDefinition(beanName)) {
            beanName = beanName.substring(1);
        }
        if (context.processedBeans.contains(beanName)) {
            return;
        }
        String[] dependentBeans = beanFactory.getDependentBeans(beanName);
        LOGGER.debug("the bean '{}' is destroyed, and it is depended by {}", beanName, Arrays.toString(dependentBeans));
        doDestroyBean(context, beanName);
    }

    private void doDestroyBean(SpringBeanReloadContext context, String beanName) {
        context.processedBeans.add(beanName);
        Object singletonObject = beanFactory.getSingleton(beanName);
        if (singletonObject != null) {
            context.destroyClasses.add(ClassUtils.getUserClass(singletonObject).getName());
        }
        BeanFactoryProcessor.destroySingleton(beanFactory, beanName);
    }

    private static void invokeBeanFactoryPostProcessors(DefaultListableBeanFactory factory) {
        try {
            LOGGER.debug("try to invoke PostProcessorRegistrationDelegate");
            invokePostProcessorRegistrationDelegate(factory);
        } catch (ClassNotFoundException | NoSuchMethodException t) {
            LOGGER.debug("Failed to invoke PostProcessorRegistrationDelegate, possibly Spring version is 3.x or less, {}", t.getMessage());
            invokeBeanFactoryPostProcessors0(factory);
        } catch (Exception e) {
            LOGGER.error("Failed to invoke PostProcessorRegistrationDelegate", e);
            throw new RuntimeException(e);
        }
    }

    private static void invokePostProcessorRegistrationDelegate(DefaultListableBeanFactory factory) throws NoSuchMethodException,
            ClassNotFoundException, InvocationTargetException, IllegalAccessException {
        Class<?> clazz = Class.forName("org.springframework.context.support.PostProcessorRegistrationDelegate",
                true, factory.getClass().getClassLoader());
        Method method = clazz.getDeclaredMethod("invokeBeanFactoryPostProcessors",
                ConfigurableListableBeanFactory.class, List.class);
        method.setAccessible(true);
        method.invoke(null, factory, Collections.emptyList());
    }

    private static void invokeBeanFactoryPostProcessors0(DefaultListableBeanFactory factory) {
        String[] bdrppNames = factory.getBeanNamesForType(BeanDefinitionRegistryPostProcessor.class, true, false);
        for (String name : bdrppNames) {
            BeanDefinitionRegistryPostProcessor pp = factory.getBean(name, BeanDefinitionRegistryPostProcessor.class);
            try {
                pp.postProcessBeanDefinitionRegistry(factory);
            } catch (Exception e) {
                LOGGER.debug("Failed to invoke BeanDefinitionRegistryPostProcessor: {}, reason:{}",
                        pp.getClass().getName(), e.getMessage());
            }
            pp.postProcessBeanDefinitionRegistry(factory);
        }

        for (String name : bdrppNames) {
            BeanDefinitionRegistryPostProcessor pp = factory.getBean(name, BeanDefinitionRegistryPostProcessor.class);
            try {
                pp.postProcessBeanFactory(factory);
            } catch (Exception e) {
                LOGGER.debug("Failed to invoke BeanDefinitionRegistryPostProcessor: {}, reason:{}",
                        pp.getClass().getName(), e.getMessage());
                LOGGER.trace("Failed to invoke BeanDefinitionRegistryPostProcessor", e);
            }
        }

        String[] bfppNames = factory.getBeanNamesForType(BeanFactoryPostProcessor.class, true, false);
        for (String name : bfppNames) {
            if (Arrays.asList(bdrppNames).contains(name)) {
                continue;
            }
            BeanFactoryPostProcessor pp = factory.getBean(name, BeanFactoryPostProcessor.class);
            try {
                pp.postProcessBeanFactory(factory);
            } catch (Exception e) {
                LOGGER.debug("Failed to invoke BeanDefinitionRegistryPostProcessor: {}, reason:{}",
                        pp.getClass().getName(), e.getMessage());
                LOGGER.trace("Failed to invoke BeanDefinitionRegistryPostProcessor", e);
            }
        }
    }

    private static void addBeanPostProcessors(DefaultListableBeanFactory factory) {
        String[] names = factory.getBeanNamesForType(BeanPostProcessor.class, true, false);
        LOGGER.debug("try to add BeanPostProcessor: {}", Arrays.asList(names));
        for (String name : names) {
            BeanPostProcessor pp = factory.getBean(name, BeanPostProcessor.class);
            factory.addBeanPostProcessor(pp);
            LOGGER.trace("Add BeanPostProcessor '{}' that mapping to {}", name, ObjectUtils.identityToString(pp));
        }
    }

    @Override
    public String toString() {
        final StringBuilder sb = new StringBuilder("SpringBeanReload{");
        synchronized (contextLock) {
            sb.append("classes=").append(reloadContext.classes);
            sb.append(", properties=").append(reloadContext.properties);
            sb.append(", yamls=").append(reloadContext.yamls);
            sb.append(", xmls=").append(reloadContext.xmls);
            sb.append(", newScanBeanDefinitions=").append(reloadContext.newScanBeanDefinitions);
            sb.append(", changedBeanNames=").append(reloadContext.changedBeanNames);
            sb.append('}');
        }
        return sb.toString();
    }
}
