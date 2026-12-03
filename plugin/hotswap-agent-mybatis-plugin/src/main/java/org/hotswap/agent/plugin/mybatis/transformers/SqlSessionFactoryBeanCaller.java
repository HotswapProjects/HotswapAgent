package org.hotswap.agent.plugin.mybatis.transformers;

import org.apache.ibatis.session.Configuration;
import org.apache.ibatis.session.SqlSessionFactoryBuilder;
import org.hotswap.agent.util.ReflectionHelper;
import org.mybatis.spring.SqlSessionFactoryBean;
import org.springframework.core.io.FileSystemResource;
import org.springframework.core.io.Resource;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.regex.Pattern;

public class SqlSessionFactoryBeanCaller {

    // the root element of a mapper XML
    private static final Pattern MAPPER = Pattern.compile("<mapper\\s[^>]*namespace\\s*=");

    public static Configuration proxyConfiguration(Object factoryBean, Configuration configuration) {
        return (Configuration) ReflectionHelper.invoke(factoryBean, SqlSessionFactoryBean.class,
                MyBatisTransformers.CONFIGURATION_PROXY_METHOD, new Class[] {Configuration.class}, configuration);
    }

    public static void setFactoryBean(SqlSessionFactoryBuilder builder, Object factoryBean) {
        ReflectionHelper.invoke(builder, SqlSessionFactoryBuilder.class,
                MyBatisTransformers.FACTORYBEAN_SET_METHOD, new Class[] {Object.class}, factoryBean);
    }

    /**
     * Add a new mapper XML to the mapper locations of the factory bean, if one of them is a file of the same
     * directory. The factory bean has the files its locations matched at the start only.
     *
     * @return true if the file is a mapper location now
     */
    public static synchronized boolean addMapperLocation(Object factoryBean, File file) {
        Resource[] mapperLocations = (Resource[]) ReflectionHelper.get(factoryBean, "mapperLocations");
        if (mapperLocations == null) {
            return false;
        }
        boolean sameDirectory = false;
        for (Resource mapperLocation : mapperLocations) {
            File mapperFile = getFile(mapperLocation);
            if (file.equals(mapperFile)) {
                // added before and not read yet, e.g. it could not be parsed
                return true;
            }
            sameDirectory |= mapperFile != null && file.getParentFile().equals(mapperFile.getParentFile());
        }
        if (!sameDirectory || !isMapper(file)) {
            return false;
        }
        Resource[] withFile = Arrays.copyOf(mapperLocations, mapperLocations.length + 1);
        withFile[mapperLocations.length] = new FileSystemResource(file);
        ReflectionHelper.set(factoryBean, "mapperLocations", withFile);
        return true;
    }

    /**
     * Build the factory again. The factory bean fails to build with a mapper location that does not exist, so such
     * a location is left out. It is not forgotten: the file may be back for the next build, e.g. after a clean
     * build of the project.
     */
    public static synchronized void buildSqlSessionFactory(Object factoryBean) {
        Resource[] mapperLocations = (Resource[]) ReflectionHelper.get(factoryBean, "mapperLocations");
        if (mapperLocations != null) {
            List<Resource> existing = new ArrayList<>();
            for (Resource mapperLocation : mapperLocations) {
                if (mapperLocation != null && mapperLocation.exists()) {
                    existing.add(mapperLocation);
                }
            }
            ReflectionHelper.set(factoryBean, "mapperLocations", existing.toArray(new Resource[0]));
        }
        try {
            ReflectionHelper.invoke(factoryBean, "buildSqlSessionFactory");
        } finally {
            if (mapperLocations != null) {
                ReflectionHelper.set(factoryBean, "mapperLocations", mapperLocations);
            }
        }
    }

    // null if the location is not a file, e.g. it is in a jar
    private static File getFile(Resource mapperLocation) {
        try {
            return mapperLocation == null ? null : mapperLocation.getFile();
        } catch (IOException e) {
            return null;
        }
    }

    // The directory may have other XML files, and a new file may not be written yet.
    private static boolean isMapper(File file) {
        try {
            String xml = new String(Files.readAllBytes(file.toPath()), StandardCharsets.ISO_8859_1);
            return MAPPER.matcher(xml).find();
        } catch (IOException e) {
            return false;
        }
    }
}
