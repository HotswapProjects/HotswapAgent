package org.hotswap.agent.plugin.mybatisplus.proxy;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import org.apache.ibatis.builder.BaseBuilder;
import org.apache.ibatis.parsing.XNode;
import org.apache.ibatis.parsing.XPathParser;
import org.apache.ibatis.session.Configuration;
import org.hotswap.agent.javassist.util.proxy.MethodHandler;
import org.hotswap.agent.javassist.util.proxy.ProxyFactory;
import org.hotswap.agent.javassist.util.proxy.ProxyObject;
import org.hotswap.agent.logging.AgentLogger;
import org.hotswap.agent.plugin.mybatis.proxy.SpringMybatisConfigurationProxy;
import org.hotswap.agent.plugin.mybatis.transformers.MyBatisTransformers;
import org.hotswap.agent.plugin.mybatis.transformers.XPathParserCaller;
import org.hotswap.agent.plugin.mybatisplus.transformers.MybatisPlusConfigurationCaller;
import org.hotswap.agent.util.ReflectionHelper;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.util.HashMap;
import java.util.Map;

/**
 * The Class ConfigurationProxy.
 */
public class ConfigurationPlusProxy {

    private static AgentLogger LOGGER = AgentLogger.getLogger(ConfigurationPlusProxy.class);

    private static Map<BaseBuilder, ConfigurationPlusProxy> proxiedConfigurations = new HashMap<>();

    public static ConfigurationPlusProxy getWrapper(BaseBuilder configBuilder) {
        /*
         * MyBatis runs in MyBatis-Spring mode, so there is no need to cache configuration-related data.
         * The related reload operations are handled by SpringMybatisConfigurationProxy
         */
        if (SpringMybatisConfigurationProxy.runningBySpringMybatis()) {
            LOGGER.debug("MyBatis runs in MyBatis-Spring mode, so there is no need to cache configuration-related data");
            return new ConfigurationPlusProxy(configBuilder);
        }
        LOGGER.info("configBuilder add");

        if (!proxiedConfigurations.containsKey(configBuilder)) {
            proxiedConfigurations.put(configBuilder, new ConfigurationPlusProxy(configBuilder));
        }
        return proxiedConfigurations.get(configBuilder);
    }

    public static void refreshProxiedConfigurations() {
        LOGGER.info("refreshProxiedConfigurations, size=" + proxiedConfigurations.size());
        for (ConfigurationPlusProxy wrapper : proxiedConfigurations.values())
            try {
                wrapper.refreshProxiedConfiguration();
            } catch (Exception e) {
                e.printStackTrace();
            }
    }

    private ConfigurationPlusProxy(BaseBuilder configBuilder) {
        this.configBuilder = configBuilder;
    }

    public void refreshProxiedConfiguration() throws NoSuchMethodException, InvocationTargetException, IllegalAccessException {
        this.configuration = new MybatisConfiguration();
        ReflectionHelper.invoke(configBuilder, MyBatisTransformers.REFRESH_METHOD);
    }

    private BaseBuilder configBuilder;
    private Configuration configuration;
    private Configuration proxyInstance;

    public Configuration proxy(Configuration origConfiguration) {
        if (origConfiguration == null) {
            return null;
        }
        this.configuration = origConfiguration;
        if (proxyInstance == null) {
            ProxyFactory factory = new ProxyFactory();
            factory.setSuperclass(origConfiguration.getClass());

            try {
                proxyInstance = (Configuration) factory.create(new Class[0], null, new ConfigurationHandler());
            } catch (Exception e) {
                throw new Error("Unable instantiate Configuration proxy", e);
            }
        }
        return proxyInstance;
    }

    /**
     * Returns the ConfigurationPlusProxy that made the given proxy in {@link #proxy(Configuration)}, or null if the
     * configuration is not such a proxy.
     */
    public static ConfigurationPlusProxy of(Configuration configuration) {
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
            configBuilder.getClass().getDeclaredMethod(method, XNode.class);
        } catch (NoSuchMethodException e) {
            // older versions
            method = "mapperElement";
        }
        ReflectionHelper.invoke(configBuilder, configBuilder.getClass(), method, new Class[]{XNode.class},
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

        ConfigurationPlusProxy owner() {
            return ConfigurationPlusProxy.this;
        }
    }

    public static boolean isMybatisEntity(Class<?> clazz) {
        LOGGER.debug("isMybatisEntity, clazz={}, configuration size={}", clazz, proxiedConfigurations.size());
        for (ConfigurationPlusProxy configurationProxy : proxiedConfigurations.values()) {
            if (MybatisPlusConfigurationCaller.isMybatisObj(configurationProxy.configuration, clazz)) {
                return true;
            }
        }

        return false;
    }


}