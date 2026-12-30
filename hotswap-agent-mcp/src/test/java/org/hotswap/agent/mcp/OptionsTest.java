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
package org.hotswap.agent.mcp;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class OptionsTest {

    @Test
    public void parsesBothForms() {
        assertEquals(new Options(null, null, false), Options.parse());
        assertEquals(new Options("12", null, false), Options.parse("--pid", "12"));
        assertEquals(new Options("12", null, false), Options.parse("--pid=12"));
        assertEquals(new Options(null, "service:jmx:x?a=b", false), Options.parse("--jmx-url=service:jmx:x?a=b"));
        assertTrue(Options.parse("--help").help());
    }

    @Test
    public void rejectsInvalidOptions() {
        assertThrows(IllegalArgumentException.class, () -> Options.parse("--port", "1"));
        assertThrows(IllegalArgumentException.class, () -> Options.parse("--pid"));
        assertThrows(IllegalArgumentException.class, () -> Options.parse("--pid", "app"));
        assertThrows(IllegalArgumentException.class, () -> Options.parse("--pid=1", "--jmx-url=x"));
    }
}
