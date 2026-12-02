package com.hmdp.config;

import org.junit.jupiter.api.Test;
import org.redisson.api.RLock;
import org.redisson.api.RedissonClient;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.data.redis.connection.DataType;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

@SpringBootTest(classes = RedissonReentrantLockTest.TestConfig.class, properties = {
        "spring.redis.host=127.0.0.1", "spring.redis.port=6379", "spring.redis.database=0",
        "spring.redis.password="
})
class RedissonReentrantLockTest {
    private static final String KEY = "test:redisson:reentrant";

    @Configuration
    @EnableAutoConfiguration
    @Import(RedissonConfig.class)
    static class TestConfig { }

    @Autowired private RedissonClient redisson;
    @Autowired private StringRedisTemplate redis;

    @Test
    void reentrantLock() {
        RLock lock = redisson.getLock(KEY);
        System.out.println("========== 开始可重入锁实验 ==========");
        method1(lock);
        state("步骤5：method1 第二次释放后", lock, 0);
        System.out.println("========== 实验结束 ==========");
    }

    private void method1(RLock lock) {
        System.out.println("步骤1：method1 获取锁，线程ID：" + Thread.currentThread().getId());
        assertTrue(lock.tryLock(), "测试锁正被其他线程持有");
        try {
            System.out.println("method1 获取锁成功");
            state("method1 获取后", lock, 1);
            System.out.println("步骤2：method1 调用 method2");
            method2(lock);
        } finally {
            try {
                state("method1 释放前", lock, 1);
            } finally {
                lock.unlock();
            }
        }
    }

    private void method2(RLock lock) {
        System.out.println("步骤3：method2 再次获取锁，线程ID：" + Thread.currentThread().getId());
        lock.lock();
        try {
            System.out.println("method2 获取锁成功，模拟业务执行完成");
            state("method2 获取后", lock, 2);
        } finally {
            try {
                state("步骤4：method2 释放前", lock, 2);
            } finally {
                lock.unlock();
            }
        }
        state("method2 第一次释放后", lock, 1);
    }

    private void state(String label, RLock lock, int expectedCount) {
        Boolean exists = redis.hasKey(KEY);
        DataType type = redis.type(KEY);
        Object value = type == DataType.HASH ? redis.opsForHash().entries(KEY) : "<无 Hash>";
        Long ttl = redis.getExpire(KEY, TimeUnit.MILLISECONDS);
        int count = lock.getHoldCount();
        System.out.println("[" + label + "] Key=" + KEY + ", 存在=" + exists
                + ", Type=" + type + ", Value=" + value + ", TTL(ms)=" + ttl
                + ", 当前线程持有次数=" + count);
        assertEquals(expectedCount, count);
        assertEquals(expectedCount > 0, Boolean.TRUE.equals(exists));
        assertEquals(expectedCount > 0 ? DataType.HASH : DataType.NONE, type);
    }
}
