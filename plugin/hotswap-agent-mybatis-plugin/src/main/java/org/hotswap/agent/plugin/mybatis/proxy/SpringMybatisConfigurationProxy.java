package org.hotswap.agent.plugin.mybatis.proxy;

import org.apache.ibatis.session.Configuration;
import org.hotswap.agent.annotation.TestOnly;
import org.hotswap.agent.plugin.mybatis.transformers.ConfigurationCaller;
import org.hotswap.agent.util.ReflectionHelper;

import java.util.HashMap;
import java.util.Map;

public class SpringMybatisConfigurationProxy {

    protected static Map<Object, SpringMybatisConfigurationProxy> proxiedConfigurations = new HashMap<>();

    public SpringMybatisConfigurationProxy(Object sqlSessionFactoryBean) {
        this.sqlSessionFactoryBean = sqlSessionFactoryBean;
    }

    public static SpringMybatisConfigurationProxy getWrapper(Object sqlSessionFactoryBean) {
        return proxiedConfigurations.computeIfAbsent(
                sqlSessionFactoryBean,
                SpringMybatisConfigurationProxy::new
        );
    }

    public static boolean runningBySpringMybatis() {
        return !proxiedConfigurations.isEmpty();
    }

    public static void refreshProxiedConfigurations() {
        for (SpringMybatisConfigurationProxy wrapper : proxiedConfigurations.values())
            try {
                ConfigurationCaller.clearLoadedResources(wrapper.configuration);
                wrapper.refreshProxiedConfiguration();
                SpringMapperFactoryBean.reload();
            } catch (Exception e) {
                e.printStackTrace();
            }
    }

    public void refreshProxiedConfiguration() {
        // Without a configuration set, the factory bean would build a new one, which the mapper beans do not use.
        try {
            if (ReflectionHelper.get(this.sqlSessionFactoryBean, "configuration") == null) {
                ReflectionHelper.set(this.sqlSessionFactoryBean, "configuration", this.configuration);
            }
        } catch (IllegalArgumentException e) {
            // MyBatis-Spring before 1.3.0 has no configuration in the factory bean
        }
        if (this.configLocationProxy != null) {
            // The factory bean does not parse its configLocation into this configuration again.
            this.configLocationProxy.reloadMappers();
        }
        ReflectionHelper.invoke(this.sqlSessionFactoryBean, "buildSqlSessionFactory");
    }

    private Object sqlSessionFactoryBean;
    public Configuration configuration;
    private ConfigurationProxy configLocationProxy;

    public Configuration proxy(Configuration origConfiguration) {
        // With a configLocation, this is the proxy made for the XMLConfigBuilder. A reload reads and changes the fields
        // of the configuration it passes the calls to.
        configLocationProxy = ConfigurationProxy.of(origConfiguration);
        configuration = configLocationProxy != null ? configLocationProxy.getConfiguration() : origConfiguration;
        return origConfiguration;
    }

    public static boolean isMybatisEntity(Class<?> clazz) {
        for (SpringMybatisConfigurationProxy configurationProxy : proxiedConfigurations.values()) {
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
