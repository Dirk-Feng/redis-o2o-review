package com.hmdp.utils;

import cn.hutool.core.util.StrUtil;
import cn.hutool.json.JSONObject;
import cn.hutool.json.JSONUtil;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

import java.time.LocalDateTime;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;

import static com.hmdp.utils.RedisConstants.*;

@Component
@Slf4j
public class CacheClient {

    private final StringRedisTemplate stringRedisTemplate;
    public CacheClient(StringRedisTemplate stringRedisTemplate) {
        this.stringRedisTemplate = stringRedisTemplate;
    }

    public void set(String key, Object value, Long time, TimeUnit unit) {
        stringRedisTemplate.opsForValue().set(key, JSONUtil.toJsonStr(value), time, unit);
    }
    public void setWithLogicalExpire(String key, Object value, Long time, TimeUnit unit) {

        // 设置逻辑过期对象
        RedisData redisData = new RedisData();
        redisData.setData(value);
        redisData.setExpireTime(LocalDateTime.now().plusSeconds(unit.toSeconds(time)));
        // 写入redis
        stringRedisTemplate.opsForValue().set(key, JSONUtil.toJsonStr(redisData));
    }


    public <R, ID> R queryWithPassThrough(
             String keyPrefix, ID id, Class<R> type, Function<ID, R> dbFallback, Long time, TimeUnit unit) {
        // 查缓存
        String key = keyPrefix + id;
        String json = stringRedisTemplate.opsForValue().get(key);
        // 是否存在
        if (StrUtil.isNotEmpty(json)) {
            return JSONUtil.toBean(json, type);
        }
        // StrUtil.isNotEmpty("") // false -> 判断一下是否是人为加的空 if ""
        if (json != null) {
            return null;
        }

        // not exists
        // 查数据库不知道是什么方法 得让调用者传进来
        R r = dbFallback.apply(id);
        if (r == null) {
            // 防止缓存穿透, 写入空对象
            stringRedisTemplate.opsForValue().set(key, "", CACHE_NULL_TTL, TimeUnit.MINUTES);
            return null;
        }
        // 不为null
        this.set(key, r, time, unit);

        return r;
    }

    private static final ExecutorService CACHE_REBUILD_EXECUTOR = Executors.newFixedThreadPool(10);

    public <R, ID> R queryWithLogicalExpire(
            String keyPrefix, ID id,  Class<R> type, Function<ID, R> dbFallback, Long time, TimeUnit unit) {
        // 查缓存
        String key = keyPrefix + id;
        String json = stringRedisTemplate.opsForValue().get(key);
        // 是否存在
        if (StrUtil.isEmpty(json)) {
            // 没命中
            return null;
        }
        // 命中
        // 反序列化为对象
        // 判断是否过期
        // 没过期 返回商户信息
        // 过期 尝试互斥锁
        //          是否拿到锁
        //          没有->返回商铺信息 (最大的不同)
        //          拿到锁->独立线程去访问数据库
        RedisData redisData = JSONUtil.toBean(json, RedisData.class);
        // 因为data不一定保存的一定是shop 但是写到这里面就肯定知道是data是shop 后续封装得先写成JSONObject
        R r = JSONUtil.toBean((JSONObject) redisData.getData(), type);
        LocalDateTime expireTime = redisData.getExpireTime();

        if (expireTime.isAfter(LocalDateTime.now())) {
            // 没过期
            return r;
        }

        // 过期了
        String lockKey = LOCK_SHOP_KEY + id;
        boolean isLock = tryLock(lockKey);

        if (isLock) {
            // 新开一个线程
            CACHE_REBUILD_EXECUTOR.submit(() -> {
                try {
                    // 查询数据库
                    R r1 = dbFallback.apply(id);
                    if (r1 == null) {
                        log.warn("重建缓存时数据不存在，key={}", key);
                        return;
                    }
                    // 写入redis
                    this.setWithLogicalExpire(key, r1, time, unit);
                    log.info("缓存成功");
                } catch (Exception e) {
                    log.error("重建商铺缓存失败，id={}", id, e);
                } finally {
                    unLock(lockKey);
                }
            });
        }

        return r;
    }


    // 获取锁
    private boolean tryLock(String key)
    {
        return Boolean.TRUE.equals(
                stringRedisTemplate.opsForValue().setIfAbsent(
                        key, "1", 10, TimeUnit.SECONDS));
    }
    // 释放锁
    private void unLock(String key)
    {
        stringRedisTemplate.delete(key);
    }

}
