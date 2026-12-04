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
package org.hotswap.agent.plugin.mybatis.proxy;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.util.HashMap;
import java.util.Map;

import org.apache.ibatis.builder.xml.XMLConfigBuilder;
import org.apache.ibatis.parsing.XNode;
import org.apache.ibatis.parsing.XPathParser;
import org.apache.ibatis.session.Configuration;
import org.hotswap.agent.annotation.TestOnly;
import org.hotswap.agent.javassist.util.proxy.MethodHandler;
import org.hotswap.agent.javassist.util.proxy.ProxyFactory;
import org.hotswap.agent.javassist.util.proxy.ProxyObject;
import org.hotswap.agent.logging.AgentLogger;
import org.hotswap.agent.plugin.mybatis.transformers.ConfigurationCaller;
import org.hotswap.agent.plugin.mybatis.transformers.MyBatisTransformers;
import org.hotswap.agent.plugin.mybatis.transformers.XPathParserCaller;
import org.hotswap.agent.util.ReflectionHelper;

/**
 * The Class ConfigurationProxy.
 *
 * @author Vladimir Dvorak
 */
public class ConfigurationProxy {

    private static AgentLogger LOGGER = AgentLogger.getLogger(ConfigurationProxy.class);

    private static final Map<XMLConfigBuilder, ConfigurationProxy> proxiedConfigurations = new HashMap<>();

    public static ConfigurationProxy getWrapper(XMLConfigBuilder configBuilder) {
        /*
         * MyBatis runs in MyBatis-Spring mode, so there is no need to cache configuration-related data.
         * The related reload operations are handled by SpringMybatisConfigurationProxy
         */
        if (SpringMybatisConfigurationProxy.runningBySpringMybatis()) {
            LOGGER.debug("MyBatis runs in MyBatis-Spring mode, so there is no need to cache configuration-related data");
            return new ConfigurationProxy(configBuilder);
        }

        return proxiedConfigurations.computeIfAbsent(
                configBuilder,
                ConfigurationProxy::new
        );
    }

    public static void refreshProxiedConfigurations() {
        for (ConfigurationProxy wrapper : proxiedConfigurations.values())
            try {
                wrapper.refreshProxiedConfiguration();
            } catch (Exception e) {
                e.printStackTrace();
            }
    }

    private ConfigurationProxy(XMLConfigBuilder configBuilder) {
        this.configBuilder = configBuilder;
    }

    public void refreshProxiedConfiguration() throws NoSuchMethodException, InvocationTargetException, IllegalAccessException {
        this.configuration = new Configuration();
        ReflectionHelper.invoke(configBuilder, MyBatisTransformers.REFRESH_METHOD);
    }

    private final XMLConfigBuilder configBuilder;
    private Configuration configuration;
    private Configuration proxyInstance;

    public Configuration proxy(Configuration origConfiguration) {
        this.configuration = origConfiguration;
        if (proxyInstance == null) {
            ProxyFactory factory = new ProxyFactory();
            factory.setSuperclass(Configuration.class);

            try {
                proxyInstance = (Configuration) factory.create(new Class[0], null, new ConfigurationHandler());
            } catch (Exception e) {
                throw new Error("Unable instantiate Configuration proxy", e);
            }
        }
        return proxyInstance;
    }

    /**
     * Returns the ConfigurationProxy that made the given proxy in {@link #proxy(Configuration)}, or null if the
     * configuration is not such a proxy.
     */
    public static ConfigurationProxy of(Configuration configuration) {
        if (configuration instanceof ProxyObject) {
            MethodHandler handler = ((ProxyObject) configuration).getHandler();
            if (handler instanceof ConfigurationHandler) {
                return ((ConfigurationHandler) handler).owner();
            }
        }
        return null;
    }

    /**
     * The configuration the proxy passes the calls to. The fields of the proxy itself are not used.
     */
    public Configuration getConfiguration() {
        return configuration;
    }

    /**
     * Parses the mappers of the configuration file again, as the file is now.
     */
    public void reloadMappers() {
        XPathParser parser = (XPathParser) ReflectionHelper.get(configBuilder, "parser");
        XPathParserCaller.refreshDocument(parser);
        String method = "mappersElement";
        try {
            XMLConfigBuilder.class.getDeclaredMethod(method, XNode.class);
        } catch (NoSuchMethodException e) {
            // MyBatis 3.5.9 and older
            method = "mapperElement";
        }
        ReflectionHelper.invoke(configBuilder, XMLConfigBuilder.class, method, new Class[]{XNode.class},
                parser.evalNode("/configuration/mappers"));
    }

    private class ConfigurationHandler implements MethodHandler {
        @Override
        public Object invoke(Object self, Method overridden, Method forwarder, Object[] args) throws Throwable {
            try {
                return overridden.invoke(configuration, args);
            } catch (InvocationTargetException e) {
                // MyBatis catches the exceptions of the configuration, e.g. of a result map not parsed yet
                throw e.getCause();
            }
        }

        ConfigurationProxy owner() {
            return ConfigurationProxy.this;
        }
    }

    public static boolean isMybatisEntity(Class<?> clazz) {
        for (ConfigurationProxy configurationProxy : proxiedConfigurations.values()) {
            if (ConfigurationCaller.isMybatisObj(configurationProxy.configuration, clazz)) {
                return true;
            }
        }

        return false;
    }

    @TestOnly
    protected static void reset() {
        proxiedConfigurations.clear();
    }
}
