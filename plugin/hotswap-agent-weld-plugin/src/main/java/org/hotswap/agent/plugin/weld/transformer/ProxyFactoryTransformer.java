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
package org.hotswap.agent.plugin.weld.transformer;

import org.hotswap.agent.annotation.OnClassLoadEvent;
import org.hotswap.agent.config.PluginManager;
import org.hotswap.agent.javassist.CannotCompileException;
import org.hotswap.agent.javassist.ClassPool;
import org.hotswap.agent.javassist.CtClass;
import org.hotswap.agent.javassist.CtConstructor;
import org.hotswap.agent.javassist.NotFoundException;
import org.hotswap.agent.javassist.expr.ExprEditor;
import org.hotswap.agent.javassist.expr.MethodCall;
import org.hotswap.agent.plugin.cdi.HaCdiCommons;
import org.hotswap.agent.plugin.weld.WeldPlugin;
import org.hotswap.agent.util.PluginManagerInvoker;

/**
 * Hook into ProxyFactory constructors to register proxy factory into WeldPlugin. If WeldPlugin is not initialized in proxy factory
 * classLoader (ModuleClassLoader) then the proxy factory is not registered - it happens most likely in case of system beans proxy factories.
 *
 * @author Vladimir Dvorak
 */
public class ProxyFactoryTransformer {

    private static final String DELEGATE = "org.hotswap.agent.plugin.weld.command.ProxyClassLoadingDelegate";

    /**
     * Patch ProxyFactory class.
     * - add factory registration into constructor
     * - bypasses the ClassLoader (Weld 2) or ProxyServices (Weld 3) lookup during proxy regeneration
     * - redefines an existing proxy instead of defining it again in createProxyClass()
     *
     * @param classPool the class pool
     * @param ctClass   the ProxyFactory class
     * @throws NotFoundException      the not found exception
     * @throws CannotCompileException the cannot compile exception
     */
    @OnClassLoadEvent(classNameRegexp = "org.jboss.weld.bean.proxy.ProxyFactory")
    public static void patchProxyFactory(ClassPool classPool, CtClass ctClass) throws NotFoundException, CannotCompileException {
        if (HaCdiCommons.isJakarta(classPool)) {
            return;
        }
        CtClass[] constructorParams = new CtClass[] {
            classPool.get("java.lang.String"),
            classPool.get("java.lang.Class"),
            classPool.get("java.util.Set"),
            //classPool.get("java.lang.String"),
            classPool.get("javax.enterprise.inject.spi.Bean"),
            classPool.get("boolean")
        };

        CtConstructor declaredConstructor = ctClass.getDeclaredConstructor(constructorParams);

        // TODO : we should find constructor without this() call and put registration only into this one
        declaredConstructor.insertAfter("{" +
            "java.lang.Class originalClass = (this.bean != null) ? this.bean.getBeanClass() : this.proxiedBeanType;" +
            "java.lang.ClassLoader loader = originalClass.getClassLoader();" +
            "if (loader==null) {"+
                "loader = Thread.currentThread().getContextClassLoader();" +
            "}" +
            "if (" + PluginManager.class.getName() + ".getInstance().isPluginInitialized(\"" + WeldPlugin.class.getName() + "\", loader)) {" +
                PluginManagerInvoker.buildCallPluginMethod("loader", WeldPlugin.class, "registerProxyFactory",
                        "this", "java.lang.Object",
                        "bean", "java.lang.Object",
                        "loader", "java.lang.ClassLoader",
                        "proxiedBeanType", "java.lang.Class"
                ) +
            "}" +
        "}");

        // Weld before 3.1.7 can use either lookup, depending on ProxyServices.supportsClassDefining().
        ctClass.getDeclaredMethod("getProxyClass").instrument(new ExprEditor() {
            @Override
            public void edit(MethodCall call) throws CannotCompileException {
                if (call.getMethodName().equals("loadClass") && (call.getClassName().equals("java.lang.ClassLoader")
                        || call.getClassName().equals("org.jboss.weld.serialization.spi.ProxyServices"))) {
                    call.replace("{ $_ = " + DELEGATE + ".checkProxyLookup($proceed($$)); }");
                }
            }
        });

        // Weld 3.1.7 moved toClass from ClassFileUtils to ProxyFactory.
        ctClass.getDeclaredMethod("createProxyClass").instrument(new ExprEditor() {
            @Override
            public void edit(MethodCall call) throws CannotCompileException {
                if (call.getMethodName().equals("toClass") && (call.getClassName().equals(ctClass.getName())
                        || call.getClassName().equals("org.jboss.weld.util.bytecode.ClassFileUtils"))) {
                    call.replace("{ $_ = " + DELEGATE + ".reloadProxy($1); if ($_ == null) $_ = $proceed($$); }");
                }
            }
        });
    }
}
