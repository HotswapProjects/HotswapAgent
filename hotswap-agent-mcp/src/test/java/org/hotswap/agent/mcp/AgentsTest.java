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

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import org.junit.Test;

public class AgentsTest {

    @Test
    public void doesNotRetryWhileTimedOutCallIsStillBlocked() throws Exception {
        Agents agents = new Agents(Options.parse());
        CountDownLatch interrupted = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        try {
            assertThrows(ToolException.class, () -> agents.execute("one", 1, () -> {
                try {
                    release.await();
                } catch (InterruptedException e) {
                    interrupted.countDown();
                    // Simulate I/O which does not return on interruption.
                    release.await();
                }
                return "late";
            }));
            assertTrue(interrupted.await(5, TimeUnit.SECONDS));
            ToolException retry = assertThrows(ToolException.class, () -> agents.execute("one", 1, () -> "retry"));
            assertTrue(retry.getMessage().contains("previous call"));
            assertEquals("ok", agents.execute("two", 5, () -> "ok"));
        } finally {
            release.countDown();
        }
    }
}
