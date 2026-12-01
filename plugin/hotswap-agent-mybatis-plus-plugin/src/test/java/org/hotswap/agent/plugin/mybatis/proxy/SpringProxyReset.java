package org.hotswap.agent.plugin.mybatis.proxy;

/**
 * Forgets the SqlSessionFactoryBean of a Spring test class: while the plugin knows one, it refreshes only the Spring
 * configurations, not the one of a later test class without Spring.
 */
public class SpringProxyReset {
    public static void reset() {
        SpringMybatisConfigurationProxy.reset();
    }
}
