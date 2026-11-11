package com.foodmate.infrastructure.knowledge;

import io.milvus.v2.client.ConnectConfig;
import io.milvus.v2.client.MilvusClientV2;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Condition;
import org.springframework.context.annotation.ConditionContext;
import org.springframework.context.annotation.Conditional;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.type.AnnotatedTypeMetadata;

/** Milvus Java SDK 连接装配；只有明确选择 milvus backend 时才创建客户端。 */
@Configuration
@Conditional(MilvusConfiguration.MilvusBackendCondition.class)
public class MilvusConfiguration {

    /** 检查知识索引或营养索引是否显式启用 Milvus。 */
    public static final class MilvusBackendCondition implements Condition {
        @Override
        public boolean matches(ConditionContext context, AnnotatedTypeMetadata metadata) {
            return usesMilvus(context, "foodmate.rag.java-index.backend")
                    || usesMilvus(context, "foodmate.rag.nutrition-index.backend");
        }

        private boolean usesMilvus(ConditionContext context, String property) {
            String backend = context.getEnvironment().getProperty(property);
            return backend != null && "milvus".equalsIgnoreCase(backend.trim());
        }
    }

    @Bean(destroyMethod = "close")
    MilvusClientV2 milvusClient(
            @Value("${foodmate.rag.milvus.uri:${FOODMATE_RAG_MILVUS_URI:http://localhost:19530}}")
                    String uri,
            @Value("${foodmate.rag.milvus.token:${FOODMATE_RAG_MILVUS_TOKEN:}}") String token,
            @Value("${foodmate.rag.milvus.database:${FOODMATE_RAG_MILVUS_DATABASE:default}}")
                    String database,
            @Value("${foodmate.rag.milvus.connect-timeout-ms:5000}") long connectTimeoutMs,
            @Value("${foodmate.rag.milvus.rpc-deadline-ms:10000}") long rpcDeadlineMs) {
        if (uri == null || uri.isBlank() || database == null || database.isBlank())
            throw new IllegalArgumentException("Milvus connection settings are invalid");
        if (connectTimeoutMs <= 0 || rpcDeadlineMs <= 0)
            throw new IllegalArgumentException("Milvus timeout settings are invalid");
        ConnectConfig.ConnectConfigBuilder builder =
                ConnectConfig.builder()
                        .uri(uri.trim())
                        .dbName(database.trim())
                        .connectTimeoutMs(connectTimeoutMs)
                        .rpcDeadlineMs(rpcDeadlineMs)
                        .enablePrecheck(true);
        if (token != null && !token.isBlank()) builder.token(token.trim());
        return new MilvusClientV2(builder.build());
    }
}
