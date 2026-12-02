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
package org.hotswap.agent.plugin.mybatis.transformers;

import java.io.FileInputStream;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.io.InputStream;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import org.hotswap.agent.logging.AgentLogger;

/**
 * Lets XMLMapperBuilder read a mapper XML that MyBatis loads from a jar from its changed copy in a watched
 * directory (watchResources or extraClasspath) instead.
 * <p/>
 * This class must run in App classloader.
 */
public class XMLMapperBuilderCaller {
    private static final AgentLogger LOGGER = AgentLogger.getLogger(XMLMapperBuilderCaller.class);

    // path of the mapper in the class path -> changed file
    private static final Map<String, String> changedFiles = new ConcurrentHashMap<>();

    /**
     * Return the path in the class path of a mapper resource, as MyBatis or MyBatis-Spring name it, e.g.
     * "URL [jar:file:/app/lib/dao.jar!/mapper/UserMapper.xml]" or "mapper/UserMapper.xml".
     *
     * @param resource the resource name given to XMLMapperBuilder
     * @return the path, e.g. "mapper/UserMapper.xml", or null if unknown
     */
    public static String getResourcePath(String resource) {
        if (resource == null) {
            return null;
        }
        String path = resource;
        // the description of a Spring resource, e.g. "class path resource [mapper/UserMapper.xml]"
        int start = path.indexOf('[');
        if (start >= 0 && path.endsWith("]")) {
            path = path.substring(start + 1, path.length() - 1);
        }
        int jarSeparator = path.lastIndexOf("!/");
        if (jarSeparator >= 0) {
            return path.substring(jarSeparator + 2);
        }
        if (path.contains(":")) {
            return null;
        }
        return path.startsWith("/") ? path.substring(1) : path;
    }

    /**
     * Remember the changed file of a mapper, it is read instead of the resource from now on.
     *
     * @param resourcePath the path of the mapper in the class path
     * @param file         the changed file
     */
    public static void setChangedFile(String resourcePath, String file) {
        changedFiles.put(resourcePath, file);
    }

    /**
     * Return the stream of the changed file of the mapper, if there is one, otherwise the given stream.
     *
     * @param inputStream the stream of the mapper resource
     * @param resource    the resource name given to XMLMapperBuilder
     * @return the stream to read the mapper from
     */
    public static InputStream openChangedFile(InputStream inputStream, String resource) {
        if (changedFiles.isEmpty()) {
            return inputStream;
        }
        String resourcePath = getResourcePath(resource);
        String file = resourcePath == null ? null : changedFiles.get(resourcePath);
        if (file == null) {
            return inputStream;
        }
        try {
            InputStream changed = new FileInputStream(file);
            LOGGER.debug("Reading mapper '{}' from the changed file '{}'", resource, file);
            close(inputStream);
            return changed;
        } catch (FileNotFoundException e) {
            LOGGER.warning("Changed mapper file '{}' not found, reading '{}'", file, resource);
            return inputStream;
        }
    }

    private static void close(InputStream inputStream) {
        try {
            if (inputStream != null) {
                inputStream.close();
            }
        } catch (IOException e) {
            LOGGER.debug("Unable to close the mapper stream", e);
        }
    }
}
