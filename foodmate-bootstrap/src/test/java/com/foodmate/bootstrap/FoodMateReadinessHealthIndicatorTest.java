package com.foodmate.bootstrap;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import io.minio.BucketExistsArgs;
import io.minio.MinioClient;
import java.util.List;
import org.apache.rocketmq.client.producer.DefaultMQProducer;
import org.apache.rocketmq.common.message.MessageQueue;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.actuate.health.Health;
import org.springframework.boot.actuate.health.Status;
import org.springframework.data.redis.connection.RedisConnection;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.jdbc.core.JdbcTemplate;

class FoodMateReadinessHealthIndicatorTest {
    @Test
    void reportsAllRequiredDependenciesUp() throws Exception {
        JdbcTemplate jdbcTemplate = mock(JdbcTemplate.class);
        ObjectProvider<JdbcTemplate> jdbcProvider = provider(jdbcTemplate);
        RedisConnectionFactory redisFactory = mock(RedisConnectionFactory.class);
        ObjectProvider<RedisConnectionFactory> redisProvider = provider(redisFactory);
        RedisConnection redisConnection = mock(RedisConnection.class);
        MinioClient minioClient = mock(MinioClient.class);
        ObjectProvider<MinioClient> minioProvider = provider(minioClient);
        ObjectProvider<DefaultMQProducer> producerProvider = mock(ObjectProvider.class);
        DefaultMQProducer producer = mock(DefaultMQProducer.class);

        when(jdbcTemplate.queryForObject("SELECT 1", Integer.class)).thenReturn(1);
        when(redisFactory.getConnection()).thenReturn(redisConnection);
        when(redisConnection.ping()).thenReturn("PONG");
        when(minioClient.bucketExists(any(BucketExistsArgs.class))).thenReturn(true);
        when(producerProvider.getIfAvailable()).thenReturn(producer);
        when(producer.fetchPublishMessageQueues("foodmate-agent-command-v1"))
                .thenReturn(List.of(mock(MessageQueue.class)));

        Health health =
                new FoodMateReadinessHealthIndicator(
                                jdbcProvider,
                                redisProvider,
                                minioProvider,
                                producerProvider,
                                "foodmate-private",
                                true,
                                "rocketmq",
                                "foodmate-agent-command-v1")
                        .health();

        assertThat(health.getStatus()).isEqualTo(Status.UP);
        assertThat(health.getDetails())
                .containsEntry("postgresql", "UP")
                .containsEntry("redis", "UP")
                .containsEntry("minio", "UP")
                .containsEntry("rocketmq", "UP");
    }

    @Test
    void skipsOptionalRedisAndRocketMqChecksWhenDisabled() throws Exception {
        JdbcTemplate jdbcTemplate = mock(JdbcTemplate.class);
        ObjectProvider<JdbcTemplate> jdbcProvider = provider(jdbcTemplate);
        RedisConnectionFactory redisFactory = mock(RedisConnectionFactory.class);
        ObjectProvider<RedisConnectionFactory> redisProvider = provider(redisFactory);
        MinioClient minioClient = mock(MinioClient.class);
        ObjectProvider<MinioClient> minioProvider = provider(minioClient);
        ObjectProvider<DefaultMQProducer> producerProvider = mock(ObjectProvider.class);

        when(jdbcTemplate.queryForObject("SELECT 1", Integer.class)).thenReturn(1);
        when(minioClient.bucketExists(any(BucketExistsArgs.class))).thenReturn(true);

        Health health =
                new FoodMateReadinessHealthIndicator(
                                jdbcProvider,
                                redisProvider,
                                minioProvider,
                                producerProvider,
                                "foodmate-private",
                                false,
                                "http",
                                "foodmate-agent-command-v1")
                        .health();

        assertThat(health.getStatus()).isEqualTo(Status.UP);
        assertThat(health.getDetails())
                .containsEntry("redis", "SKIPPED")
                .containsEntry("rocketmq", "SKIPPED");
    }

    @Test
    void returnsDownWithoutExposingDependencyException() throws Exception {
        JdbcTemplate jdbcTemplate = mock(JdbcTemplate.class);
        ObjectProvider<JdbcTemplate> jdbcProvider = provider(jdbcTemplate);
        RedisConnectionFactory redisFactory = mock(RedisConnectionFactory.class);
        ObjectProvider<RedisConnectionFactory> redisProvider = provider(redisFactory);
        MinioClient minioClient = mock(MinioClient.class);
        ObjectProvider<MinioClient> minioProvider = provider(minioClient);
        ObjectProvider<DefaultMQProducer> producerProvider = mock(ObjectProvider.class);

        when(jdbcTemplate.queryForObject("SELECT 1", Integer.class))
                .thenThrow(new IllegalStateException("database password must not be exposed"));
        when(minioClient.bucketExists(any(BucketExistsArgs.class))).thenReturn(true);

        Health health =
                new FoodMateReadinessHealthIndicator(
                                jdbcProvider,
                                redisProvider,
                                minioProvider,
                                producerProvider,
                                "foodmate-private",
                                false,
                                "http",
                                "foodmate-agent-command-v1")
                        .health();

        assertThat(health.getStatus()).isEqualTo(Status.DOWN);
        assertThat(health.getDetails()).containsEntry("postgresql", "DOWN");
        assertThat(health.getDetails().values())
                .noneMatch(value -> String.valueOf(value).contains("password"));
    }

    private static <T> ObjectProvider<T> provider(T value) {
        ObjectProvider<T> provider = mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(value);
        return provider;
    }
}
