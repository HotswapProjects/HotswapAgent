package org.hotswap.agent.plugin.mybatis.transformers;

import org.apache.ibatis.binding.MapperRegistry;
import org.apache.ibatis.mapping.ParameterMap;
import org.apache.ibatis.mapping.ResultMap;
import org.apache.ibatis.session.Configuration;
import org.hotswap.agent.util.ReflectionHelper;

import java.io.File;
import java.util.Map;
import java.util.Set;

public class ConfigurationCaller {
    /**
     * Forgets the resources loaded into the configuration, so that a reload parses each of them once again.
     */
    public static void clearLoadedResources(Configuration configuration) {
        ((Set<?>) ReflectionHelper.get(configuration, "loadedResources")).clear();
    }

    /**
     * Forgets the elements that wait for one not parsed yet, e.g. a statement for its result map. A reload parses
     * them again, and one left from an earlier version of a file may never be resolved and fail every statement.
     */
    public static void clearIncompleteElements(Configuration configuration) {
        configuration.getIncompleteStatements().clear();
        configuration.getIncompleteResultMaps().clear();
        configuration.getIncompleteCacheRefs().clear();
        configuration.getIncompleteMethods().clear();
    }

    /**
     * A mapper XML next to its mapper interface, e.g. com/app/UserMapper.xml, is read when the mapper is added.
     *
     * @return true if the file is next to a mapper interface of the configuration
     */
    public static boolean isXmlOfMapper(Configuration configuration, File file) {
        String path = file.getPath().replace(File.separatorChar, '/');
        for (Class<?> mapper : configuration.getMapperRegistry().getMappers()) {
            if (path.endsWith("/" + mapper.getName().replace('.', '/') + ".xml")) {
                return true;
            }
        }
        return false;
    }

    public static boolean isMybatisObj(Configuration configuration, Class<?> clazz) {
        // is Mybatis result obj
        Object resultMapsObj = ReflectionHelper.get(configuration, "resultMaps");
        if (resultMapsObj != null) {
            Map resultMaps = (Map) resultMapsObj;
            for (Object resultMapObj : resultMaps.values()) {
                if (!(resultMapObj instanceof ResultMap)) {
                    continue;
                }
                ResultMap resultMap = (ResultMap) resultMapObj;
                if (clazz.getName().equals(resultMap.getType().getName())) {
                    return true;
                }
            }
        }

        // is Mybatis parameter obj
        Object parameterMapsObj = ReflectionHelper.get(configuration, "parameterMaps");
        if (parameterMapsObj != null) {
            Map parameterMaps = (Map) parameterMapsObj;
            for (Object parameterMapObj : parameterMaps.values()) {
                if (!(parameterMapObj instanceof ParameterMap)) {
                    continue;
                }
                ParameterMap parameterMap = (ParameterMap) parameterMapObj;
                if (clazz.getName().equals(parameterMap.getType().getName())) {
                    return true;
                }
            }
        }

        // is Mybatis mapper obj
        Object mapperRegistryObj = ReflectionHelper.get(configuration, "mapperRegistry");
        if (mapperRegistryObj != null) {
            MapperRegistry mapperRegistry = (MapperRegistry) mapperRegistryObj;
            for (Class<?> mapper : mapperRegistry.getMappers()) {
                if (clazz.getName().equals(mapper.getName())) {
                    return true;
                }
            }
        }

        return false;
    }
}
