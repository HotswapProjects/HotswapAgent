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
package org.hotswap.agent.plugin.weld_jakarta.command;

import static org.junit.Assert.assertEquals;

import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.Map;

import org.hotswap.agent.plugin.weld_jakarta.BeanReloadStrategy;
import org.junit.Test;

public class BeanClassRefreshCommandTest {

    /**
     * A class is redefined twice before its bean is reloaded, e.g. when autoHotswap sees two changes of the class file. The
     * second time it has the new signature already. Compared with that one, the bean was not reloaded.
     */
    @Test
    public void beanIsComparedWithSignatureBeforeFirstRedefinition() {
        Map<String, String> oldFullSignatures = new HashMap<>();
        Map<String, String> oldSignatures = new HashMap<>();

        BeanClassRefreshCommand.collectOldSignatures(Arrays.asList(newCommand("old"), newCommand("new")), oldFullSignatures,
                oldSignatures);

        assertEquals(Collections.singletonMap("test.Bean", "old full"), oldFullSignatures);
        assertEquals(Collections.singletonMap("test.Bean", "old by strategy"), oldSignatures);
    }

    private static BeanClassRefreshCommand newCommand(String version) {
        return new BeanClassRefreshCommand(null, "archive", new HashMap<>(), "test.Bean", version + " full", version + " proxy",
                version + " by strategy", BeanReloadStrategy.CLASS_CHANGE);
    }
}
