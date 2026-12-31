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
package org.hotswap.agent.plugin.weld_jakarta.transformer;

import org.hotswap.agent.annotation.OnClassLoadEvent;
import org.hotswap.agent.javassist.CannotCompileException;
import org.hotswap.agent.javassist.ClassPool;
import org.hotswap.agent.javassist.CtClass;
import org.hotswap.agent.javassist.CtMethod;
import org.hotswap.agent.javassist.NotFoundException;
import org.hotswap.agent.javassist.expr.ExprEditor;
import org.hotswap.agent.javassist.expr.MethodCall;
import org.hotswap.agent.logging.AgentLogger;
import org.hotswap.agent.plugin.cdi.HaCdiCommons;

public class AbstractClassBeanTransformer {

    private static AgentLogger LOGGER = AgentLogger.getLogger(AbstractClassBeanTransformer.class);

    /**
     *
     * @param ctClass
     * @param classPool
     * @throws NotFoundException
     * @throws CannotCompileException
     */
    @OnClassLoadEvent(classNameRegexp = "org.jboss.weld.bean.AbstractClassBean")
    public static void transformAbstractClassBean(CtClass ctClass, ClassPool classPool) throws NotFoundException, CannotCompileException {
        if (!HaCdiCommons.isJakarta(classPool)) {
            return;
        }
        CtMethod method = ctClass.getDeclaredMethod("cleanupAfterBoot");
        method.setBody("{ }");
        LOGGER.debug("AbstractClassBean.cleanupAfterBoot patched");
    }

    /**
     * WildFly allows Weld to drop the observers of ProcessInjectionTarget once the application has started. They have to
     * process the new injection target of a redefined bean too, e.g. the one of resteasy-cdi.
     */
    @OnClassLoadEvent(classNameRegexp = "org.jboss.weld.manager.BeanManagerImpl")
    public static void keepInjectionTargetObservers(CtClass ctClass, ClassPool classPool) throws NotFoundException, CannotCompileException {
        if (!HaCdiCommons.isJakarta(classPool)) {
            return;
        }
        ctClass.getDeclaredMethod("cleanupAfterBoot").instrument(new ExprEditor() {
            @Override
            public void edit(MethodCall m) throws CannotCompileException {
                if (m.getMethodName().equals("removeIf")) {
                    m.replace("{" +
                            "java.util.List kept = new java.util.ArrayList();" +
                            "for (java.util.Iterator i = $0.iterator(); i.hasNext(); ) {" +
                                "jakarta.enterprise.inject.spi.ObserverMethod observer = (jakarta.enterprise.inject.spi.ObserverMethod) i.next();" +
                                "if (org.jboss.weld.util.reflection.Reflections.getRawType(observer.getObservedType())" +
                                        " == jakarta.enterprise.inject.spi.ProcessInjectionTarget.class) {" +
                                    "kept.add(observer);" +
                                "}" +
                            "}" +
                            "$_ = $proceed($$);" +
                            "kept.removeAll($0);" +
                            "$0.addAll(kept);" +
                        "}");
                }
            }
        });
        LOGGER.debug("BeanManagerImpl.cleanupAfterBoot patched");
    }
}
