package org.hotswap.agent.plugin.mybatis.proxy;

import org.apache.ibatis.session.Configuration;
import org.hotswap.agent.annotation.TestOnly;
import org.hotswap.agent.plugin.mybatis.transformers.ConfigurationCaller;
import org.hotswap.agent.plugin.mybatis.transformers.SqlSessionFactoryBeanCaller;
import org.hotswap.agent.util.ReflectionHelper;

import java.io.File;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

public class SpringMybatisConfigurationProxy {

    protected static Map<Object, SpringMybatisConfigurationProxy> proxiedConfigurations =
            new ConcurrentHashMap<>();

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
                ConfigurationCaller.clearIncompleteElements(wrapper.configuration);
                wrapper.refreshProxiedConfiguration();
                SpringMapperFactoryBean.reload();
            } catch (Exception e) {
                e.printStackTrace();
            }
    }

    /**
     * Make the next refresh read a new mapper XML: a file in a directory of the mapper locations of a factory bean
     * is added to them, a file next to its mapper interface is read with the mapper.
     *
     * @return true if a refresh reads the file
     */
    public static boolean addMapperXml(String fileName) {
        File file = new File(fileName);
        boolean added = false;
        for (SpringMybatisConfigurationProxy wrapper : proxiedConfigurations.values()) {
            added |= SqlSessionFactoryBeanCaller.addMapperLocation(wrapper.sqlSessionFactoryBean, file)
                    || wrapper.configuration != null && ConfigurationCaller.isXmlOfMapper(wrapper.configuration, file);
        }
        return added;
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
        // The factory bean does not parse its configLocation into this configuration again.
        reloadConfigLocationMappers();
        SqlSessionFactoryBeanCaller.buildSqlSessionFactory(this.sqlSessionFactoryBean);
    }

    protected void reloadConfigLocationMappers() {
        if (this.configLocationProxy != null) {
            this.configLocationProxy.reloadMappers();
        }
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
