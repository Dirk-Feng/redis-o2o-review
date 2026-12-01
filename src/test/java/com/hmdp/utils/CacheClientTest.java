package com.hmdp.utils;

import cn.hutool.json.JSONUtil;
import com.hmdp.entity.Shop;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;

import java.time.LocalDateTime;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class CacheClientTest {
    @Test
    void expiredValueIsReturnedBeforeAsyncRebuildWritesLogicalExpiration() throws Exception {
        StringRedisTemplate redis = mock(StringRedisTemplate.class);
        @SuppressWarnings("unchecked")
        ValueOperations<String, String> values = mock(ValueOperations.class);
        when(redis.opsForValue()).thenReturn(values);
        RedisData cached = new RedisData();
        cached.setData(new Shop().setId(1L).setName("old"));
        cached.setExpireTime(LocalDateTime.now().minusSeconds(1));
        when(values.get("cache:shop:1")).thenReturn(JSONUtil.toJsonStr(cached));
        when(values.setIfAbsent(anyString(), anyString(), anyLong(), any(TimeUnit.class))).thenReturn(true);

        CountDownLatch allowRebuild = new CountDownLatch(1);
        CountDownLatch written = new CountDownLatch(1);
        AtomicReference<String> saved = new AtomicReference<>();
        doAnswer(invocation -> {
            saved.set(invocation.getArgument(1));
            written.countDown();
            return null;
        }).when(values).set(eq("cache:shop:1"), anyString());

        CacheClient client = new CacheClient(redis);
        try {
            Shop result = client.queryWithLogicalExpire("cache:shop:", 1L, Shop.class, id -> {
                try {
                    if (!allowRebuild.await(5, TimeUnit.SECONDS)) throw new IllegalStateException("timeout");
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException(e);
                }
                return new Shop().setId(id).setName("new");
            }, 20L, TimeUnit.SECONDS);
            assertEquals("old", result.getName());
            assertEquals(1, written.getCount());
            allowRebuild.countDown();
            assertTrue(written.await(5, TimeUnit.SECONDS));
            RedisData rebuilt = JSONUtil.toBean(saved.get(), RedisData.class);
            assertTrue(rebuilt.getExpireTime().isAfter(LocalDateTime.now()));
            assertEquals("new", JSONUtil.parseObj(rebuilt.getData()).getStr("name"));
        } finally {
            allowRebuild.countDown();
        }
    }
}
