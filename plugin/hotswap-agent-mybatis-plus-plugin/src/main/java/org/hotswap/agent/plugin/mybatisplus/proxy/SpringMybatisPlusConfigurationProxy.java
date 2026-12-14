package org.hotswap.agent.plugin.mybatisplus.proxy;

import org.apache.ibatis.session.Configuration;
import org.hotswap.agent.logging.AgentLogger;
import org.hotswap.agent.plugin.mybatis.proxy.SpringMybatisConfigurationProxy;
import org.hotswap.agent.plugin.mybatisplus.transformers.MybatisPlusConfigurationCaller;

public class SpringMybatisPlusConfigurationProxy extends SpringMybatisConfigurationProxy {

    private static AgentLogger LOGGER = AgentLogger.getLogger(SpringMybatisPlusConfigurationProxy.class);

    private ConfigurationPlusProxy configLocationPlusProxy;

    public SpringMybatisPlusConfigurationProxy(Object sqlSessionFactoryBean) {
        super(sqlSessionFactoryBean);
    }

    public static SpringMybatisPlusConfigurationProxy getWrapper(Object sqlSessionFactoryBean) {
        return (SpringMybatisPlusConfigurationProxy) proxiedConfigurations.computeIfAbsent(
                sqlSessionFactoryBean,
                SpringMybatisPlusConfigurationProxy::new
        );
    }

    @Override
    public Configuration proxy(Configuration origConfiguration) {
        // With a configLocation, this is the proxy made for the MybatisXMLConfigBuilder. A reload reads and changes
        // the fields of the configuration it passes the calls to.
        configLocationPlusProxy = ConfigurationPlusProxy.of(origConfiguration);
        if (configLocationPlusProxy == null) {
            return super.proxy(origConfiguration);
        }
        configuration = configLocationPlusProxy.getConfiguration();
        return origConfiguration;
    }

    @Override
    protected void reloadConfigLocationMappers() {
        if (configLocationPlusProxy != null) {
            configLocationPlusProxy.reloadMappers();
        } else {
            super.reloadConfigLocationMappers();
        }
    }

    public static boolean isMybatisPlusEntity(Class<?> clazz) {
        LOGGER.debug("isMybatisEntity, clazz={}, configuration size={}", clazz, proxiedConfigurations.size());
        for (SpringMybatisConfigurationProxy configurationProxy : proxiedConfigurations.values()) {
            if (MybatisPlusConfigurationCaller.isMybatisObj(configurationProxy.configuration, clazz)) {
                return true;
            }
        }

        return false;
    }
}
