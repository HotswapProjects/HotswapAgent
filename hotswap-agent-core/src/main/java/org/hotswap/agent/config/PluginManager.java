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
package org.hotswap.agent.config;

import java.io.IOException;
import java.lang.instrument.ClassDefinition;
import java.lang.instrument.Instrumentation;
import java.security.ProtectionDomain;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.locks.ReentrantLock;

import com.jetbrains.Hotswap;
import com.jetbrains.JBR;
import org.hotswap.agent.command.Scheduler;
import org.hotswap.agent.command.impl.SchedulerImpl;
import org.hotswap.agent.logging.AgentLogger;
import org.hotswap.agent.reload.ReloadTracker;
import org.hotswap.agent.util.HotswapTransformer;
import org.hotswap.agent.util.classloader.ClassLoaderDefineClassPatcher;
import org.hotswap.agent.watch.Watcher;
import org.hotswap.agent.watch.WatcherFactory;

/**
 * The main agent plugin manager, well-known singleton controller.
 *
 * @author Jiri Bubnik
 */
public class PluginManager {
    private static AgentLogger LOGGER = AgentLogger.getLogger(PluginManager.class);

    public static final String PLUGIN_PACKAGE = "org.hotswap.agent.plugin";

    ////////////////////////// MANAGER SINGLETON /////////////////////////////////////

    // singleton instance
    private static PluginManager INSTANCE = new PluginManager();

    /**
     * Get the singleton instance of the plugin manager.
     */
    public static PluginManager getInstance() {
        return INSTANCE;
    }

    // ensure singleton
    private PluginManager() {
        hotswapTransformer = new HotswapTransformer();
        pluginRegistry = new PluginRegistry(this, classLoaderPatcher);
    }

    // the instrumentation API
    private Instrumentation instrumentation;

    private Object hotswapLock = new Object();
    private ReentrantLock initClassLoaderLock = new ReentrantLock();

    //////////////////////////   PLUGINS /////////////////////////////////////

    /**
     * Returns a plugin instance by its type and classLoader.
     *
     * @param clazz       type name of the plugin (IllegalArgumentException class is not known to the classLoader)
     * @param classLoader classloader of the plugin
     * @return plugin instance or null if not found
     */
    public Object getPlugin(String clazz, ClassLoader classLoader) {
        try {
            return getPlugin(Class.forName(clazz), classLoader);
        } catch (ClassNotFoundException e) {
            throw new IllegalArgumentException("Plugin class not found " + clazz, e);
        }
    }

    /**
     * Returns a plugin instance by its type and classLoader.
     *
     * @param clazz       type of the plugin
     * @param classLoader classloader of the plugin
     * @param <T>         type of the plugin to return correct instance.
     * @return the plugin or null if not found.
     */
    public <T> T getPlugin(Class<T> clazz, ClassLoader classLoader) {
        return pluginRegistry.getPlugin(clazz, classLoader);
    }

    /**
     * Check if plugin is initialized in classLoader.
     *
     * @param pluginClassName type of the plugin
     * @param classLoader classloader of the plugin
     * @return true/false
     */
    public boolean isPluginInitialized(String pluginClassName, ClassLoader classLoader) {
        Class<Object> pluginClass = pluginRegistry.getPluginClass(pluginClassName);
        return pluginClass != null && pluginRegistry.hasPlugin(pluginClass, classLoader, false);
    }

    /**
     * Check if plugin is disabled by the configuration of classLoader (or of its nearest parent with a
     * configuration).
     * <p>
     * Code inserted into a server class may serve an application class loader other than its own one, e.g. on
     * WildFly a class of a Weld module initializes the plugin for a deployment. The transformation of the server
     * class follows the configuration of the server class loader, so the inserted code has to check the
     * configuration of the application class loader itself.
     *
     * @param pluginClassName type of the plugin
     * @param classLoader application classloader
     * @return true if the plugin is disabled in the classloader
     */
    public boolean isPluginDisabled(String pluginClassName, ClassLoader classLoader) {
        PluginConfiguration pluginConfiguration = getPluginConfiguration(classLoader);
        return pluginConfiguration != null
                && pluginConfiguration.isDisabledPlugin(pluginRegistry.getPluginClass(pluginClassName));
    }

    /**
     * Initialize the singleton plugin manager.
     * <ul>
     * <li>Create a new resource watcher using WatcherFactory and start it in separate thread.</li>
     * <li>Create a new scheduler and start it in separate thread.</li>
     * <li>Scan for plugins</li>
     * <li>Register HotswapTransformer with the javaagent instrumentation class</li>
     * </ul>
     *
     * @param instrumentation javaagent instrumentation.
     */
    public void init(Instrumentation instrumentation) {
        this.instrumentation = instrumentation;
        AgentLogger.setListener(reloadTracker);

        if (watcher == null) {
            try {
                watcher = new WatcherFactory().getWatcher();
            } catch (IOException e) {
                LOGGER.debug("Unable to create default watcher.", e);
            }
        }
        watcher.run();

        if (scheduler == null) {
            String property = System.getProperty("hotswapagent.disableJbrHotswap");
            boolean isOnClsRedefinedSupported = JBR.isHotswapSupported() && !Boolean.parseBoolean(property);
            scheduler = new SchedulerImpl(isOnClsRedefinedSupported, reloadTracker,
                    Boolean.parseBoolean(System.getProperty("hotswapagent.jmx", "true"))
                            ? () -> HotswapAgentManagement.register(this) : null);
            if (isOnClsRedefinedSupported) {
                JBR.getHotswap().addListener(new Hotswap.Listener() {
                    @Override
                    public void onClassesRedefined() {
                        scheduler.onClassesRedefined();
                    }
                });
            }
        }
        scheduler.run();

        // create default configuration from this classloader
        ClassLoader classLoader = getClass().getClassLoader();

        classLoaderConfigurations.put(classLoader, new PluginConfiguration(classLoader));

        pluginRegistry.scanPlugins(getClass().getClassLoader(), PLUGIN_PACKAGE);

        LOGGER.debug("Registering transformer ");
        instrumentation.addTransformer(hotswapTransformer);
    }

    ClassLoaderDefineClassPatcher classLoaderPatcher = new ClassLoaderDefineClassPatcher();
    Map<ClassLoader, PluginConfiguration> classLoaderConfigurations = Collections.synchronizedMap(new HashMap<>());
    Set<ClassLoaderInitListener> classLoaderInitListeners = new HashSet<>();

    public void registerClassLoaderInitListener(ClassLoaderInitListener classLoaderInitListener) {
        classLoaderInitListeners.add(classLoaderInitListener);

        // call init on this classloader immediately, because it is already initialized
        classLoaderInitListener.onInit(getClass().getClassLoader());
    }

    public void initClassLoader(ClassLoader classLoader) {
        // use default protection domain
        initClassLoader(classLoader, classLoader.getClass().getProtectionDomain());
    }

    public void initClassLoader(ClassLoader classLoader, ProtectionDomain protectionDomain) {

        if (classLoaderConfigurations.containsKey(classLoader))
            return;

        // parent of current classloader (system/bootstrap)
        if (getClass().getClassLoader() != null &&
            classLoader != null &&
            classLoader.equals(getClass().getClassLoader().getParent()))
            return;

        PluginConfiguration parentConfiguration = initParentClassLoader(classLoader);

        // synchronize ClassLoader patching - multiple classloaders may be patched at the same time
        // and they may synchronize loading for security reasons and introduce deadlocks
        try {
            initClassLoaderLock.lock();
            if (classLoaderConfigurations.containsKey(classLoader))
                return;

            // transformation
            if (classLoader != null && classLoaderPatcher.isPatchAvailable(classLoader)) {
                classLoaderPatcher.patch(getClass().getClassLoader(), PLUGIN_PACKAGE.replace(".", "/"),
                        classLoader, protectionDomain);
            }

            // create new configuration for the classloader
            PluginConfiguration pluginConfiguration = new PluginConfiguration(parentConfiguration, classLoader, false);
            classLoaderConfigurations.put(classLoader, pluginConfiguration);
            pluginConfiguration.init();
        } finally {
            initClassLoaderLock.unlock();
        }

        // call listeners
        for (ClassLoaderInitListener classLoaderInitListener : classLoaderInitListeners)
            classLoaderInitListener.onInit(classLoader);
    }

    /**
     * Initialize the nearest parent which is not excluded, its configuration is inherited.
     *
     * @return configuration of the parent, or of the agent classloader if there is no other parent
     */
    private PluginConfiguration initParentClassLoader(ClassLoader classLoader) {
        ClassLoader agentClassLoader = getClass().getClassLoader();
        ClassLoader agentParent = agentClassLoader != null ? agentClassLoader.getParent() : null;
        ClassLoader parent = classLoader != null ? classLoader.getParent() : null;
        while (parent != null && parent != agentClassLoader && parent != agentParent) {
            if (hotswapTransformer.shouldScheduleClassLoader(parent)) {
                initClassLoader(parent);
                PluginConfiguration configuration = classLoaderConfigurations.get(parent);
                if (configuration != null) {
                    return configuration;
                }
            }
            parent = parent.getParent();
        }
        return getPluginConfiguration(agentClassLoader);
    }

    /**
     * Remove any classloader reference and close all plugin instances associated with classloader.
     * This method is called typically after webapp undeploy.
     *
     * @param classLoader the classloader to clean up
     */
    public void closeClassLoader(ClassLoader classLoader) {
        pluginRegistry.closeClassLoader(classLoader);
        classLoaderConfigurations.remove(classLoader);
        hotswapTransformer.closeClassLoader(classLoader);
        watcher.closeClassLoader(classLoader);
    }


    public PluginConfiguration getPluginConfiguration(ClassLoader classLoader) {
        // if needed, iterate to first parent loader with a known configuration
        ClassLoader loader = classLoader;
        while (loader != null && !classLoaderConfigurations.containsKey(loader))
            loader = loader.getParent();

        return classLoaderConfigurations.get(loader);
    }

    //////////////////////////   AGENT SERVICES /////////////////////////////////////

    private PluginRegistry pluginRegistry;

    /**
     * Returns the plugin registry service.
     */
    public PluginRegistry getPluginRegistry() {
        return pluginRegistry;
    }

    /**
     * Sets the plugin registry service.
     */
    public void setPluginRegistry(PluginRegistry pluginRegistry) {
        this.pluginRegistry = pluginRegistry;
    }

    protected HotswapTransformer hotswapTransformer;

    /**
     * Returns the hotswap transformer service.
     */
    public HotswapTransformer getHotswapTransformer() {
        return hotswapTransformer;
    }

    protected Watcher watcher;

    /**
     * Returns the watcher service.
     */
    public Watcher getWatcher() {
        return watcher;
    }

    protected Scheduler scheduler;

    /**
     * Returns the scheduler service.
     */
    public Scheduler getScheduler() {
        return scheduler;
    }

    private final StaticFieldPolicy staticFieldOverrides = new StaticFieldPolicy();

    public void setStaticFieldPolicy(String classPattern, String mode) {
        staticFieldOverrides.set(classPattern, mode);
    }

    public void clearStaticFieldPolicy(String classPattern) {
        staticFieldOverrides.clear(classPattern);
    }

    /** Resolve the policy before ClassInitPlugin generates the replacement initializer. */
    public String getStaticFieldPolicy(ClassLoader loader, String className) {
        String override = staticFieldOverrides.match(className);
        if (override != null) {
            return override;
        }
        PluginConfiguration config = getPluginConfiguration(loader);
        return config == null ? null : config.staticFieldMode(className);
    }

    Map<String, String> staticFieldPolicyOverrides() {
        return staticFieldOverrides.snapshot();
    }

    private final ReloadTracker reloadTracker = new ReloadTracker();

    /**
     * Returns the reports of the reloads.
     */
    public ReloadTracker getReloadTracker() {
        return reloadTracker;
    }

    /**
     * Redefine the supplied set of classes using the supplied bytecode.
     *
     * This method operates on a set in order to allow interdependent changes to more than one class at the same time
     * (a redefinition of class A can require a redefinition of class B).
     *
     * @param reloadMap class -> new bytecode
     * @see java.lang.instrument.Instrumentation#redefineClasses(java.lang.instrument.ClassDefinition...)
     */
    public void hotswap(Map<Class<?>, byte[]> reloadMap) {
        if (instrumentation == null) {
            throw new IllegalStateException("Plugin manager is not correctly initialized - no instrumentation available.");
        }

        synchronized (reloadMap) {
            if (reloadMap.isEmpty()) {
                return;
            }
            ClassDefinition[] definitions = new ClassDefinition[reloadMap.size()];
            String[] classNames = new String[reloadMap.size()];
            boolean redefined = false;
            int i = 0;
            for (Map.Entry<Class<?>, byte[]> entry : reloadMap.entrySet()) {
                classNames[i] = entry.getKey().getName();
                definitions[i++] = new ClassDefinition(entry.getKey(), entry.getValue());
            }
            try {
                synchronized (hotswapLock) {
                    scheduler.onRedefinitionStepStarted();
                    reloadTracker.agentRedefinitionStarted();
                    hotswapTransformer.getStaticInitializers().agentRedefinitionStarted();
                    Throwable error = null;
                    try {
                        LOGGER.reload("Reloading classes {} (autoHotswap)", Arrays.toString(classNames));
                        instrumentation.redefineClasses(definitions);
                        redefined = true;
                    } catch (Throwable t) {
                        error = t;
                        throw t;
                    } finally {
                        reloadTracker.agentRedefinitionFinished(reloadMap.keySet(), error);
                        scheduler.onRedefinitionStepFinished();
                        if (error != null) {
                            scheduler.onRedefinitionRejected();
                        }
                        hotswapTransformer.getStaticInitializers().agentRedefinitionFinished(redefined);
                    }
                    // under the lock, so that another hotswap of the same class cannot finish in between
                    hotswapTransformer.getRedefinedClasses().redefined(reloadMap);
                }
                LOGGER.debug("... reloaded classes {} (autoHotswap)", Arrays.toString(classNames));
            } catch (Exception e) {
                LOGGER.error("... Fail to reload classes {} (autoHotswap), msg is {}", Arrays.toString(classNames), e);
                throw new IllegalStateException("Unable to redefine classes", e);
            } finally {
                // a rejected class must not stay in the map, otherwise every later reload fails too
                reloadMap.clear();
            }
        }
    }

    /**
     * @return the instrumentation
     */
    public Instrumentation getInstrumentation() {
        return instrumentation;
    }

    /**
     * Redefine the supplied set of classes using the supplied bytecode in scheduled command. Actual hotswap is postponed by timeout
     *
     * This method operates on a set in order to allow interdependent changes to more than one class at the same time
     * (a redefinition of class A can require a redefinition of class B).
     *
     * @param reloadMap class -> new bytecode
     * @see java.lang.instrument.Instrumentation#redefineClasses(java.lang.instrument.ClassDefinition...)
     */
    public void scheduleHotswap(Map<Class<?>, byte[]> reloadMap, int timeout) {
        if (instrumentation == null) {
            throw new IllegalStateException("Plugin manager is not correctly initialized - no instrumentation available.");
        }
        getScheduler().scheduleCommand(new ScheduledHotswapCommand(reloadMap), timeout);
    }

    /**
     * Retrieves the lock used to synchronize initialization of the class loader for the plugin manager.
     *
     * @return the lock instance used for class loader initialization synchronization.
     */
    public ReentrantLock getInitClassLoaderLock() {
        return initClassLoaderLock;
    }
}
