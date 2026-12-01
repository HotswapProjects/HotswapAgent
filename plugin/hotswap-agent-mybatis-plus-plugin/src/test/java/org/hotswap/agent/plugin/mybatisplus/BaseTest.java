package org.hotswap.agent.plugin.mybatisplus;

import org.apache.ibatis.io.Resources;
import org.apache.ibatis.jdbc.ScriptRunner;
import org.hotswap.agent.plugin.hotswapper.HotSwapper;
import org.hotswap.agent.plugin.mybatis.MyBatisRefreshCommands;
import org.hotswap.agent.plugin.mybatisplus.entity.PlusUser;
import org.hotswap.agent.plugin.mybatisplus.entity.PlusUser1;
import org.hotswap.agent.plugin.mybatisplus.mapper.PlusMapper;
import org.hotswap.agent.plugin.mybatisplus.mapper.PlusMapper1;
import org.hotswap.agent.util.test.WaitHelper;

import javax.sql.DataSource;
import java.io.File;
import java.io.IOException;
import java.io.Reader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.Arrays;

import static org.junit.jupiter.api.Assertions.assertTrue;

public class BaseTest {

    private static final String FIRST_MAPPER = "org/hotswap/agent/plugin/mybatisplus/PlusMapper1.xml";

    /**
     * Sets the first version of the mapper XML. The file is not written when it has that content already: an earlier
     * test class registered it, and the refresh that its change starts would run during the tests, while the
     * statements of the mapper are not found.
     */
    protected static void initMapper() throws IOException {
        Path first = Resources.getResourceAsFile(FIRST_MAPPER).toPath();
        Path mapper = first.resolveSibling("PlusMapper.xml");
        if (!Arrays.equals(Files.readAllBytes(first), Files.readAllBytes(mapper))) {
            Files.copy(first, mapper, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    /**
     * Sets the first version of the classes and of the mapper XML again for the next test class, and waits for the
     * refreshes, so that none is left to run during its tests.
     */
    protected static void restoreFirstVersions() throws Exception {
        swapClasses(PlusUser.class, PlusUser1.class.getName());
        swapClasses(PlusMapper.class, PlusMapper1.class.getName());
        swapMapper(FIRST_MAPPER, "PlusMapper.xml");
    }

    protected static void runScript(DataSource ds, String resource) throws IOException, SQLException {
        try (Connection connection = ds.getConnection()) {
            ScriptRunner runner = new ScriptRunner(connection);
            runner.setAutoCommit(true);
            runner.setStopOnError(false);
            runner.setLogWriter(null);
            runner.setErrorLogWriter(null);
            runScript(runner, resource);
        }
    }

    private static void runScript(ScriptRunner runner, String resource)
            throws IOException, SQLException {
        try (Reader reader = Resources.getResourceAsReader(resource)) {
            runner.runScript(reader);
        }
    }

    protected static void swapMapper(String mapperNew)  throws Exception {
        swapMapper(mapperNew, "Mapper.xml");
    }


    protected static void swapMapper(String mapperNew, String dstMapperName) throws Exception {
        MyBatisRefreshCommands.reloadFlag = true;
        File f = Resources.getResourceAsFile(mapperNew);
        Files.copy(f.toPath(), f.toPath().getParent().resolve(dstMapperName), StandardCopyOption.REPLACE_EXISTING);
        assertTrue(WaitHelper.waitForCommand(new WaitHelper.Command() {
            @Override
            public boolean result() throws Exception {
                return !MyBatisRefreshCommands.reloadFlag;
            }
        }, 4000 )); // Repository is regenerated within 2*DeltaSpikePlugin.WAIT_ON_REDEFINE

        // TODO do not know why sleep is needed, maybe a separate thread in owb refresh?
        Thread.sleep(100);
    }


    public static void swapClasses(Class original, String swap) throws Exception {
        MyBatisRefreshCommands.reloadFlag = true;
        HotSwapper.swapClasses(original, swap);
        assertTrue(WaitHelper.waitForCommand(new WaitHelper.Command() {
            @Override
            public boolean result() throws Exception {
                return !MyBatisRefreshCommands.reloadFlag;
            }
        }, 4000));
    }
}
