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
import org.hotswap.agent.javassist.NotFoundException;
import org.hotswap.agent.logging.AgentLogger;
import org.hotswap.agent.plugin.cdi.HaCdiCommons;
import org.hotswap.agent.plugin.weld_jakarta.command.ComponentInstanceRegistrar;

/**
 * CDI injection of EE components (EJB) in WildFly.
 */
public class WildFlyComponentTransformer {

    private static final AgentLogger LOGGER = AgentLogger.getLogger(WildFlyComponentTransformer.class);

    /**
     * The service keeps the injection target the session bean had when the component was started. Take the current one,
     * a reload of the bean replaces it.
     */
    @OnClassLoadEvent(classNameRegexp = "org.jboss.as.weld.injection.WeldComponentService")
    public static void patchComponentService(ClassPool classPool, CtClass ctClass) throws NotFoundException, CannotCompileException {
        if (!HaCdiCommons.isJakarta(classPool)) {
            return;
        }
        ctClass.getDeclaredMethod("createInjectionContext").insertBefore(
                "if (this.injectionTarget != null && this.bean instanceof org.jboss.weld.bean.SessionBean) {" +
                    "this.injectionTarget = ((org.jboss.weld.bean.SessionBean) this.bean).getProducer();" +
                "}"
        );
        LOGGER.debug("WeldComponentService patched");
    }

    /**
     * Register each injected instance, a reload of the bean injects it again.
     */
    @OnClassLoadEvent(classNameRegexp = "org.jboss.as.weld.injection.WeldInjectionContext")
    public static void patchInjectionContext(ClassPool classPool, CtClass ctClass) throws NotFoundException, CannotCompileException {
        if (!HaCdiCommons.isJakarta(classPool)) {
            return;
        }
        ctClass.getDeclaredMethod("inject").insertAfter(
                "if (this.bean instanceof org.jboss.weld.bean.SessionBean) {" +
                    ComponentInstanceRegistrar.class.getName() + ".register(this.bean, $1);" +
                "}"
        );
        LOGGER.debug("WeldInjectionContext patched");
    }
}
