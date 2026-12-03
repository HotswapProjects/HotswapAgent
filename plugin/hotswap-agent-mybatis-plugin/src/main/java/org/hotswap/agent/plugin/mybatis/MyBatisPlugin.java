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
package org.hotswap.agent.plugin.mybatis;

import java.io.File;
import java.net.URISyntaxException;
import java.net.URL;
import java.nio.file.Paths;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

import org.hotswap.agent.annotation.*;
import org.hotswap.agent.command.Command;
import org.hotswap.agent.command.ReflectionCommand;
import org.hotswap.agent.command.Scheduler;
import org.hotswap.agent.config.PluginConfiguration;
import org.hotswap.agent.logging.AgentLogger;
import org.hotswap.agent.plugin.mybatis.proxy.ConfigurationProxy;
import org.hotswap.agent.plugin.mybatis.proxy.SpringMybatisConfigurationProxy;
import org.hotswap.agent.plugin.mybatis.transformers.MyBatisTransformers;
import org.hotswap.agent.plugin.mybatis.transformers.XMLMapperBuilderCaller;
import org.hotswap.agent.util.ReflectionHelper;

/**
 * Reload MyBatis configuration after entity create/change.
 *
 * @author Vladimir Dvorak
 */
@Plugin(name = "MyBatis",
        description = "Reload MyBatis configuration after configuration create/change.",
        testedVersions = {"All between 3.5.16"},
        expectedVersions = {"3.5.16"},
        supportClass = {MyBatisTransformers.class})
public class MyBatisPlugin {
    private static AgentLogger LOGGER = AgentLogger.getLogger(MyBatisPlugin.class);

    @Init
    Scheduler scheduler;

    @Init
    ClassLoader appClassLoader;

    Map<String, Object> configurationMap = new HashMap<>();

    // paths in the class path of the mappers that are not files
    Set<String> mapperResources = ConcurrentHashMap.newKeySet();

    Command reloadConfigurationCommand =
            new ReflectionCommand(this, MyBatisRefreshCommands.class.getName(), "reloadConfiguration");

    @Init
    public void init(PluginConfiguration pluginConfiguration) {
        LOGGER.info("MyBatis plugin initialized.");
    }

    public void registerConfigurationFile(String configFile, Object configObject) {
        if (configFile != null && !configurationMap.containsKey(configFile)) {
            LOGGER.debug("MyBatisPlugin - configuration file registered : {}", configFile);
            configurationMap.put(configFile, configObject);
        }
    }

    /**
     * Register a mapper that is not a file, e.g. in a jar, by its path in the class path. Its copy in a watched
     * directory (watchResources, extraClasspath) is matched by that path.
     */
    public void registerMapperResource(String resourcePath) {
        if (resourcePath != null && mapperResources.add(resourcePath)) {
            LOGGER.debug("MyBatisPlugin - mapper resource registered : {}", resourcePath);
        }
    }

    @OnResourceFileEvent(path = "/", filter = ".*.xml", events = {FileEvent.CREATE, FileEvent.MODIFY})
    public void registerResourceListeners(URL url) throws URISyntaxException {
        String file = Paths.get(url.toURI()).toFile().getAbsolutePath();
        boolean changed = configurationMap.containsKey(file);
        // A mapper read from this file may be read from a jar too, e.g. by a classpath*: mapper location when the
        // directory of the module is in extraClasspath. The copy in the jar must not undo the change.
        String resourcePath = findMapperResource(file);
        if (resourcePath != null) {
            LOGGER.debug("MyBatisPlugin - mapper resource {} changed in file {}", resourcePath, file);
            setChangedFile(resourcePath, file);
            changed = true;
        }
        if (!changed && addMapperXml(appClassLoader, file)) {
            LOGGER.debug("MyBatisPlugin - new mapper file {}", file);
            changed = true;
        }
        if (changed) {
            refresh(500);
        }
    }

    /**
     * Make the next refresh read a new mapper XML of MyBatis-Spring: a file in a directory of the mapper locations,
     * or next to its mapper interface.
     *
     * @return true if a refresh reads the file
     */
    public static boolean addMapperXml(ClassLoader appClassLoader, String file) {
        try {
            Class<?> proxyClass = Class.forName(SpringMybatisConfigurationProxy.class.getName(), true, appClassLoader);
            return (Boolean) ReflectionHelper.invoke(null, proxyClass, "addMapperXml", new Class[]{String.class},
                    file);
        } catch (ClassNotFoundException e) {
            LOGGER.error("Unable to add the mapper file {}", e, file);
            return false;
        }
    }

    // the longest registered path the file ends with, e.g. mapper/UserMapper.xml rather than UserMapper.xml
    private String findMapperResource(String file) {
        String path = file.replace(File.separatorChar, '/');
        String found = null;
        for (String resourcePath : mapperResources) {
            if (path.endsWith("/" + resourcePath) && (found == null || resourcePath.length() > found.length())) {
                found = resourcePath;
            }
        }
        return found;
    }

    private void setChangedFile(String resourcePath, String file) {
        try {
            Class<?> callerClass = Class.forName(XMLMapperBuilderCaller.class.getName(), true, appClassLoader);
            ReflectionHelper.invoke(null, callerClass, "setChangedFile", new Class[]{String.class, String.class},
                    resourcePath, file);
        } catch (ClassNotFoundException e) {
            LOGGER.error("Unable to register the changed mapper file {}", e, file);
        }
    }

    @OnClassLoadEvent(classNameRegexp = ".*", events = {LoadEvent.REDEFINE})
    public void registerClassListeners(Class<?> clazz) {
        if (ConfigurationProxy.isMybatisEntity(clazz) || SpringMybatisConfigurationProxy.isMybatisEntity(clazz)) {
            LOGGER.trace("Scheduling Mybatis reload for class '{}' in classLoader {}", clazz, appClassLoader);
            refresh(500);
        }
    }

    // reload the configuration - schedule a command to run in the application classloader and merge
    // duplicate commands.
    private void refresh(int timeout) {
        scheduler.scheduleCommand(reloadConfigurationCommand, timeout);
    }

}
