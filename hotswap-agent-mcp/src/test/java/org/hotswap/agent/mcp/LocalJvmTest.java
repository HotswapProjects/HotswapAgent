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

import java.io.IOException;
import java.nio.file.Path;
import java.util.List;
import java.util.Properties;

import com.sun.tools.attach.VirtualMachine;
import com.sun.tools.attach.VirtualMachineDescriptor;
import com.sun.tools.attach.spi.AttachProvider;
import org.junit.Test;

public class LocalJvmTest {

    @Test
    public void failedAttachIsReportedOnlyWhileTheProcessIsAlive() throws Exception {
        Process exited = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-version").start();
        exited.waitFor();
        long live = ProcessHandle.current().pid();
        AttachProvider provider = new FailingProvider();
        LocalJvm.Found found = LocalJvm.inspect(List.of(
                new VirtualMachineDescriptor(provider, Long.toString(live)),
                new VirtualMachineDescriptor(provider, Long.toString(exited.pid())),
                new VirtualMachineDescriptor(provider, "not-a-pid")));
        assertTrue(found.jvms().isEmpty());
        assertEquals(List.of(live), found.unresponsive());

        List<LocalJvm> known = List.of(new LocalJvm(123, "App", "/app", "2.0.5"));
        assertEquals("123", Agents.select(new LocalJvm.Found(known, List.of())));
        ToolException error = assertThrows(ToolException.class,
                () -> Agents.select(new LocalJvm.Found(known, found.unresponsive())));
        assertTrue(error.getMessage().contains("Choose the JVM"));
        assertTrue(error.getMessage().contains(Long.toString(live)));
    }

    @Test
    public void jbossMustSetItsLogManagerRegardlessOfProcessAge() throws Exception {
        Properties properties = new Properties();
        LocalJvm.checkLogManager("1", properties);
        properties.setProperty("java.class.path", "/opt/wildfly/jboss-modules.jar");
        ToolException error = assertThrows(ToolException.class, () -> LocalJvm.checkLogManager("1", properties));
        assertTrue(error.getMessage().contains("java.util.logging.manager"));
        properties.setProperty("java.util.logging.manager", "org.jboss.logmanager.LogManager");
        LocalJvm.checkLogManager("1", properties);
    }

    private static class FailingProvider extends AttachProvider {
        @Override
        public String name() {
            return "test";
        }

        @Override
        public String type() {
            return "test";
        }

        @Override
        public VirtualMachine attachVirtualMachine(String id) throws IOException {
            throw new IOException("Cannot attach");
        }

        @Override
        public List<VirtualMachineDescriptor> listVirtualMachines() {
            return List.of();
        }
    }
}
