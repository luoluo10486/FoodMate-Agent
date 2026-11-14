package com.foodmate.bootstrap.architecture;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.util.Arrays;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.Profile;
import org.springframework.core.io.Resource;
import org.springframework.core.io.support.PathMatchingResourcePatternResolver;
import org.springframework.core.type.classreading.CachingMetadataReaderFactory;
import org.springframework.core.type.classreading.MetadataReaderFactory;

/** 真实 Java 实现必须同时对本地和生产 profile 可见，stub 仍由独立 profile 提供。 */
class ProductionProfileAssemblyTest {
    @Test
    void localImplementationsAlsoDeclareProductionProfile() throws IOException {
        PathMatchingResourcePatternResolver resolver = new PathMatchingResourcePatternResolver();
        MetadataReaderFactory metadataFactory = new CachingMetadataReaderFactory(resolver);

        for (Resource resource : resolver.getResources("classpath*:com/foodmate/**/*.class")) {
            Map<String, Object> attributes =
                    metadataFactory
                            .getMetadataReader(resource)
                            .getAnnotationMetadata()
                            .getAnnotationAttributes(Profile.class.getName());
            if (attributes == null) continue;
            String[] profiles = (String[]) attributes.get("value");
            if (Arrays.asList(profiles).contains("local")) {
                assertThat(Arrays.asList(profiles))
                        .as("profile declaration for %s", resource.getDescription())
                        .contains("prod");
            }
        }
    }
}
