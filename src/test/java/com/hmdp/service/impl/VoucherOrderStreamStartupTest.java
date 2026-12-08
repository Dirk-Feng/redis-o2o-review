package com.hmdp.service.impl;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.connection.stream.Consumer;
import org.springframework.data.redis.connection.stream.ReadOffset;
import org.springframework.data.redis.connection.stream.RecordId;
import org.springframework.data.redis.connection.stream.StreamOffset;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.Collections;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

// 显式指定本地 Redis 的测试库编号，避免修改应用使用的默认库。
@EnabledIfSystemProperty(named = "seckill.stream.startup.test-db", matches = "[1-9][0-9]*")
class VoucherOrderStreamStartupTest {
    private static final String STREAM_KEY = "stream.orders";
    private static final String GROUP_NAME = "g1";

    @Test
    void createsMissingStreamAndKeepsGroupProgressAndPendingMessagesAfterRestart() throws InterruptedException {
        RedisStandaloneConfiguration configuration = new RedisStandaloneConfiguration("127.0.0.1", 6379);
        configuration.setDatabase(Integer.getInteger("seckill.stream.startup.test-db"));
        LettuceConnectionFactory connectionFactory = new LettuceConnectionFactory(configuration);
        connectionFactory.afterPropertiesSet();
        try {
            StringRedisTemplate redis = new StringRedisTemplate(connectionFactory);
            assertFalse(Boolean.TRUE.equals(redis.hasKey(STREAM_KEY)), "测试库必须没有已有的订单 Stream");
            try {
                startAndStopConsumer(redis);
                assertEquals(GROUP_NAME, redis.opsForStream().groups(STREAM_KEY).get(0).groupName());
                assertEquals(0L, redis.opsForStream().size(STREAM_KEY).longValue());

                // 读取但不确认消息，用不同的消费者名保留 Pending，避免 c1 在测试中触发真实下单。
                RecordId messageId = redis.opsForStream().add(STREAM_KEY, Collections.singletonMap("orderId", "1"));
                assertNotNull(messageId);
                redis.opsForStream().read(Consumer.from(GROUP_NAME, "startup-test"),
                        StreamOffset.create(STREAM_KEY, ReadOffset.lastConsumed()));
                assertEquals(1L, redis.opsForStream().pending(STREAM_KEY, GROUP_NAME).getTotalPendingMessages());

                startAndStopConsumer(redis);

                assertEquals(messageId.getValue(), redis.opsForStream().groups(STREAM_KEY).get(0).lastDeliveredId());
                assertEquals(1L, redis.opsForStream().pending(STREAM_KEY, GROUP_NAME).getTotalPendingMessages());
                assertEquals(1L, redis.opsForStream().size(STREAM_KEY).longValue());
            } finally {
                redis.delete(STREAM_KEY);
            }
        } finally {
            connectionFactory.destroy();
        }
    }

    private void startAndStopConsumer(StringRedisTemplate redis) throws InterruptedException {
        VoucherOrderServiceImpl service = new VoucherOrderServiceImpl();
        ReflectionTestUtils.setField(service, "stringRedisTemplate", redis);
        ExecutorService executor = (ExecutorService) ReflectionTestUtils.getField(service, "seckillOrderExecutor");
        assertNotNull(executor);
        try {
            service.startConsumer();
        } finally {
            service.stopConsumer();
            assertTrue(executor.awaitTermination(5, TimeUnit.SECONDS), "后台消费者应在关闭时退出");
        }
    }
}
