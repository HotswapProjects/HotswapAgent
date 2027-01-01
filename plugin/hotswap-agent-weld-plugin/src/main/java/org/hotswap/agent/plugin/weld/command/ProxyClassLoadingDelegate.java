/*
 * Copyright 2012, Stuart Douglas, and individual contributors as indicated
 * by the @authors tag.
 *
 * This is free software; you can redistribute it and/or modify it
 * under the terms of the GNU Lesser General Public License as
 * published by the Free Software Foundation; either version 2.1 of
 * the License, or (at your option) any later version.
 *
 * This software is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE. See the GNU
 * Lesser General Public License for more details.
 *
 * You should have received a copy of the GNU Lesser General Public
 * License along with this software; if not, write to the Free
 * Software Foundation, Inc., 51 Franklin St, Fifth Floor, Boston, MA
 * 02110-1301 USA, or see the FSF site: http://www.fsf.org.
 */
package org.hotswap.agent.plugin.weld.command;

import java.util.HashMap;
import java.util.Map;

import org.hotswap.agent.config.PluginManager;
import org.jboss.classfilewriter.ClassFile;

/**
 * The Weld proxyFactory has its class loading tasks delegated to this class, which can then have some magic applied
 * to make weld think that the class has not been loaded yet.
 *
 * @author Stuart Douglas
 * @author Vladimir Dvorak
 */
public class ProxyClassLoadingDelegate {

    private static final ThreadLocal<Map<String, Class<?>>> PROXIES = new ThreadLocal<>();

    public static void beginProxyRegeneration() {
        PROXIES.set(new HashMap<>());
    }

    public static void endProxyRegeneration() {
        PROXIES.remove();
    }

    // Keep the class returned by Weld. A container may define proxies outside the bean class loader.
    public static Class<?> checkProxyLookup(Class<?> proxy) throws ClassNotFoundException {
        Map<String, Class<?>> proxies = PROXIES.get();
        if (proxies != null) {
            proxies.put(proxy.getName(), proxy);
            throw new ClassNotFoundException("HotswapAgent");
        }
        return proxy;
    }

    public static Class<?> reloadProxy(ClassFile ct) throws Exception {
        Map<String, Class<?>> proxies = PROXIES.get();
        Class<?> proxy = proxies == null ? null : proxies.remove(ct.getName());
        if (proxy != null) {
            Map<Class<?>, byte[]> reloadMap = new HashMap<>();
            reloadMap.put(proxy, ct.toBytecode());
            PluginManager.getInstance().hotswap(reloadMap);
        }
        return proxy;
    }
}
