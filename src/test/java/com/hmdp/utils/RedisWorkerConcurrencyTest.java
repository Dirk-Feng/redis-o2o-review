package com.hmdp.utils;

import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.test.util.ReflectionTestUtils;

import javax.annotation.Resource;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

@SpringBootTest
class RedisWorkerConcurrencyTest {
    @Resource
    private RedisWorker redisWorker;

    @Resource
    private StringRedisTemplate stringRedisTemplate;

    @Test
    void generatesUniqueIdsConcurrently() throws InterruptedException {
        int taskCount = 300;
        int idsPerTask = 100;
        int expected = taskCount * idsPerTask;
        Set<Long> ids = ConcurrentHashMap.newKeySet();
        AtomicInteger generated = new AtomicInteger();
        ConcurrentLinkedQueue<Exception> failures = new ConcurrentLinkedQueue<>();
        CountDownLatch finished = new CountDownLatch(taskCount);
        ExecutorService executor = Executors.newFixedThreadPool(20);

        // RedisWorker currently has no injection annotation; wire it only for this test.
        Object previousTemplate = ReflectionTestUtils.getField(redisWorker, "stringRedisTemplate");
        ReflectionTestUtils.setField(redisWorker, "stringRedisTemplate", stringRedisTemplate);
        try {
            long start = System.currentTimeMillis();
            for (int i = 0; i < taskCount; i++) {
                executor.submit(() -> {
                    try {
                        for (int j = 0; j < idsPerTask; j++) {
                            long id = redisWorker.nextId("test-order");
                            generated.incrementAndGet();
                            ids.add(id);
                        }
                    } catch (Exception e) {
                        failures.add(e);
                    } finally {
                        finished.countDown();
                    }
                });
            }
            boolean completed = finished.await(120, TimeUnit.SECONDS);
            long elapsed = System.currentTimeMillis() - start;
            System.out.printf("生成数量: %d, 唯一数量: %d, 耗时: %d ms%n",
                    generated.get(), ids.size(), elapsed);

            assertTrue(completed, "生成任务在 120 秒内未完成");
            assertTrue(failures.isEmpty(), () -> "任务执行失败: " + failures.peek());
            assertEquals(expected, generated.get(), "成功生成的 ID 数量不正确");
            assertEquals(expected, ids.size(), "生成的 ID 存在重复");
        } finally {
            executor.shutdownNow();
            if (executor.awaitTermination(30, TimeUnit.SECONDS)) {
                ReflectionTestUtils.setField(redisWorker, "stringRedisTemplate", previousTemplate);
            }
        }
    }
}
