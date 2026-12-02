package org.hotswap.agent.plugin.mybatisplus.transformers;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.hotswap.agent.javassist.ClassPool;
import org.hotswap.agent.javassist.CtClass;
import org.hotswap.agent.javassist.LoaderClassPath;
import org.hotswap.agent.util.ReflectionHelper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * The XMLConfigBuilder of MyBatis is patched to use ConfigurationPlusProxy only when the application has MyBatis-Plus.
 */
public class MyBatisPlusTransformersTest {

    private static final String PATCHED_FIELD = "isMybatisXMLConfigBuilderPatched";

    private Object patchedBefore;

    private CtClass xmlConfigBuilder;

    @BeforeEach
    public void setUp() throws Exception {
        // the builder of MyBatis-Plus may have been patched by an earlier test
        patchedBefore = ReflectionHelper.get(null, MyBatisPlusTransformers.class, PATCHED_FIELD);
        ReflectionHelper.set(null, MyBatisPlusTransformers.class, PATCHED_FIELD, false);

        ClassPool classPool = new ClassPool();
        classPool.appendClassPath(new LoaderClassPath(getClass().getClassLoader()));
        xmlConfigBuilder = classPool.get("org.apache.ibatis.builder.xml.XMLConfigBuilder");
    }

    @AfterEach
    public void tearDown() {
        ReflectionHelper.set(null, MyBatisPlusTransformers.class, PATCHED_FIELD, patchedBefore);
    }

    @Test
    public void notPatchedWithoutMybatisPlus() throws Exception {
        ClassLoader withoutMybatisPlus = new ClassLoader(null) {
        };

        MyBatisPlusTransformers.patchXMLConfigBuilder(xmlConfigBuilder, xmlConfigBuilder.getClassPool(),
                withoutMybatisPlus);

        assertFalse(xmlConfigBuilder.isModified());
    }

    @Test
    public void patchedWithMybatisPlus() throws Exception {
        MyBatisPlusTransformers.patchXMLConfigBuilder(xmlConfigBuilder, xmlConfigBuilder.getClassPool(),
                getClass().getClassLoader());

        assertTrue(xmlConfigBuilder.isModified());
    }
}
