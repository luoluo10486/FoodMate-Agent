package com.foodmate.bootstrap;

import io.minio.BucketExistsArgs;
import io.minio.MinioClient;
import java.util.List;
import org.apache.rocketmq.client.producer.DefaultMQProducer;
import org.apache.rocketmq.common.message.MessageQueue;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.actuate.health.Health;
import org.springframework.boot.actuate.health.HealthIndicator;
import org.springframework.data.redis.connection.RedisConnection;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/** 检查 Java Runtime 接收请求所需的本地基础设施依赖。 */
@Component("foodmateReadiness")
public final class FoodMateReadinessHealthIndicator implements HealthIndicator {
    private final ObjectProvider<JdbcTemplate> jdbcTemplateProvider;
    private final ObjectProvider<RedisConnectionFactory> redisConnectionFactoryProvider;
    private final ObjectProvider<MinioClient> minioClientProvider;
    private final ObjectProvider<DefaultMQProducer> rocketMqProducerProvider;
    private final String minioBucket;
    private final boolean redisRequired;
    private final boolean rocketMqRequired;
    private final String rocketMqCommandTopic;

    FoodMateReadinessHealthIndicator(
            ObjectProvider<JdbcTemplate> jdbcTemplateProvider,
            ObjectProvider<RedisConnectionFactory> redisConnectionFactoryProvider,
            ObjectProvider<MinioClient> minioClientProvider,
            ObjectProvider<DefaultMQProducer> rocketMqProducerProvider,
            @Value("${foodmate.storage.bucket:foodmate-private}") String minioBucket,
            @Value("${foodmate.runtime.admission.enabled:false}") boolean redisRequired,
            @Value("${foodmate.runtime.transport:rocketmq}") String runtimeTransport,
            @Value("${foodmate.runtime.rocketmq.command-topic:foodmate-agent-command-v1}")
                    String rocketMqCommandTopic) {
        this.jdbcTemplateProvider = jdbcTemplateProvider;
        this.redisConnectionFactoryProvider = redisConnectionFactoryProvider;
        this.minioClientProvider = minioClientProvider;
        this.rocketMqProducerProvider = rocketMqProducerProvider;
        this.minioBucket = minioBucket;
        this.redisRequired = redisRequired;
        this.rocketMqRequired = "rocketmq".equalsIgnoreCase(runtimeTransport);
        this.rocketMqCommandTopic = rocketMqCommandTopic;
    }

    @Override
    public Health health() {
        Health.Builder builder = Health.up();
        boolean healthy = true;
        healthy &= probe(builder, "postgresql", this::checkPostgresql);
        healthy &= probe(builder, "minio", this::checkMinio);
        if (redisRequired) {
            healthy &= probe(builder, "redis", this::checkRedis);
        } else {
            builder.withDetail("redis", "SKIPPED");
        }
        if (rocketMqRequired) {
            healthy &= probe(builder, "rocketmq", this::checkRocketMq);
        } else {
            builder.withDetail("rocketmq", "SKIPPED");
        }
        return healthy ? builder.up().build() : builder.down().build();
    }

    private boolean checkPostgresql() {
        JdbcTemplate jdbcTemplate = jdbcTemplateProvider.getIfAvailable();
        if (jdbcTemplate == null) return false;
        Integer result = jdbcTemplate.queryForObject("SELECT 1", Integer.class);
        return result != null && result == 1;
    }

    private boolean checkRedis() {
        RedisConnectionFactory redisConnectionFactory =
                redisConnectionFactoryProvider.getIfAvailable();
        if (redisConnectionFactory == null) return false;
        RedisConnection connection = redisConnectionFactory.getConnection();
        try {
            return "PONG".equalsIgnoreCase(connection.ping());
        } finally {
            connection.close();
        }
    }

    private boolean checkMinio() throws Exception {
        MinioClient minioClient = minioClientProvider.getIfAvailable();
        if (minioClient == null) return false;
        return minioClient.bucketExists(
                BucketExistsArgs.builder().bucket(minioBucket.trim()).build());
    }

    private boolean checkRocketMq() throws Exception {
        DefaultMQProducer producer = rocketMqProducerProvider.getIfAvailable();
        if (producer == null) return false;
        List<MessageQueue> queues = producer.fetchPublishMessageQueues(rocketMqCommandTopic);
        return queues != null && !queues.isEmpty();
    }

    private boolean probe(Health.Builder builder, String name, Probe probe) {
        try {
            boolean available = probe.get();
            builder.withDetail(name, available ? "UP" : "DOWN");
            return available;
        } catch (Exception exception) {
            builder.withDetail(name, "DOWN");
            return false;
        }
    }

    @FunctionalInterface
    private interface Probe {
        boolean get() throws Exception;
    }
}
