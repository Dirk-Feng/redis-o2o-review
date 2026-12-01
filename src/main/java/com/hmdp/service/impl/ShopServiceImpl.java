package com.hmdp.service.impl;

import cn.hutool.core.util.StrUtil;
import cn.hutool.json.JSON;
import cn.hutool.json.JSONObject;
import cn.hutool.json.JSONUtil;
import com.hmdp.dto.Result;
import com.hmdp.entity.RedisData;
import com.hmdp.entity.Shop;
import com.hmdp.mapper.ShopMapper;
import com.hmdp.service.IShopService;
import com.baomidou.mybatisplus.extension.service.impl.ServiceImpl;
import com.hmdp.utils.CacheClient;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import javax.annotation.Resource;
import java.time.LocalDateTime;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static com.hmdp.utils.RedisConstants.*;

/**
 * <p>
 *  服务实现类
 * </p>
 *
 * @author 虎哥
 * @since 2021-12-22
 */
@Slf4j
@Service
public class ShopServiceImpl extends ServiceImpl<ShopMapper, Shop> implements IShopService {

    @Resource
    private StringRedisTemplate stringRedisTemplate;

    @Resource
    private CacheClient cacheClient;

    @Override
    public Result queryById(Long id) {
        // 防止缓存穿透
        // Shop shop =queryWithPassThrough(id);
        // Shop shop = cacheClient.queryWithPassThrough(CACHE_SHOP_KEY, id, Shop.class, this::getById, CACHE_SHOP_TTL, TimeUnit.MINUTES);

        // 互斥锁防止缓存击穿
        // Shop shop = queryWithMutex(id);

        // 逻辑过期来解决缓存击穿
        // Shop shop = queryWithLogicalExpire(id);
        Shop shop = cacheClient.queryWithLogicalExpire(
            CACHE_SHOP_KEY, id, Shop.class, this::getById, 20L, TimeUnit.SECONDS
        );
        if (shop == null) {
            return Result.fail("shop not exist");
        }
        return Result.ok(shop);
    }

     /*
     public Shop queryWithMutex(Long id) throws InterruptedException {
        // 查缓存
        String key = CACHE_SHOP_KEY + id;
        String shopJson = stringRedisTemplate.opsForValue().get(key);
        // 是否存在
        if (StrUtil.isNotEmpty(shopJson)) {
            return JSONUtil.toBean(shopJson, Shop.class);
        }
        // StrUtil.isNotEmpty("") // false -> 判断一下是否是人为加的空 if ""
        if (shopJson != null) {
            return null;
        }

        // 缓存重建
        String lockKey = LOCK_SHOP_KEY + id;
        Shop shop = null;
        boolean isLock = tryLock(lockKey);

        // 获取锁失败休眠并retry
        if  (!isLock) {
            log.info("获取锁失败，等待重试，线程={}",
                    Thread.currentThread().getName());

            Thread.sleep(50);
            return queryWithMutex(id);
        }

        try {
            // 模拟数据库查询耗时 TODO 测试后删除
            // Thread.sleep(200);
            // 成功根据id查数据库
            shop = getById(id);
            if (shop == null) {
                // 防止缓存穿透, 写入空对象
                stringRedisTemplate.opsForValue().set(key, "", CACHE_NULL_TTL, TimeUnit.MINUTES);
                return null;
            }

            stringRedisTemplate.opsForValue().set(key, JSONUtil.toJsonStr(shop),
                    CACHE_SHOP_TTL, TimeUnit.MINUTES);
        } catch (Exception e) {
            throw new RuntimeException(e);
        } finally {
            // 释放锁
            // 当数据库操作异常的时候要把锁去掉 所以用finally
            unLock(lockKey);

            // but仍然存在一种情况
            // A查询数据库的过程中 mutex已经失效了
            // B此时进入 就会获取mutex
            // 此时A又删掉mutex B的锁就会被删掉了
            // 所以需要对mutex做一个唯一标识
        }
        return shop;
    }

    public Shop queryWithPassThrough(Long id) {
        // 查缓存
        String key = CACHE_SHOP_KEY + id;
        String shopJson = stringRedisTemplate.opsForValue().get(key);
        // 是否存在
        if (StrUtil.isNotEmpty(shopJson)) {
            return JSONUtil.toBean(shopJson, Shop.class);
        }
        // StrUtil.isNotEmpty("") // false -> 判断一下是否是人为加的空 if ""
        if (shopJson != null) {
            return null;
        }

        // not exists
        Shop shop = getById(id);
        if (shop == null) {
            // 防止缓存穿透, 写入空对象
            stringRedisTemplate.opsForValue().set(key, "", CACHE_NULL_TTL, TimeUnit.MINUTES);

            return null;
        }

        stringRedisTemplate.opsForValue().set(key, JSONUtil.toJsonStr(shop),
                CACHE_SHOP_TTL, TimeUnit.MINUTES);

        return shop;
    }

    private static final ExecutorService CACHE_REBUILD_EXECUTOR = Executors.newFixedThreadPool(10);
    public Shop queryWithLogicalExpire(Long id) {
        // 查缓存
        String key = CACHE_SHOP_KEY + id;
        String shopJson = stringRedisTemplate.opsForValue().get(key);
        // 是否存在
        if (StrUtil.isEmpty(shopJson)) {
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
        RedisData redisData = JSONUtil.toBean(shopJson, RedisData.class);
        // 因为data不一定保存的一定是shop 但是写到这里面就肯定知道是data是shop 后续封装得先写成JSONObject
        Shop shop = JSONUtil.toBean((JSONObject) redisData.getData(), Shop.class);
        LocalDateTime expireTime = redisData.getExpireTime();

        if (expireTime.isAfter(LocalDateTime.now())) {
            // 没过期
            return shop;
        }

        // 过期了
        String lockKey = LOCK_SHOP_KEY + id;
        boolean isLock = tryLock(lockKey);

        if (isLock) {
            // 新开一个线程
            CACHE_REBUILD_EXECUTOR.submit(() -> {
                try {
                    // TODO 模拟缓存重建耗时，测试后删除
                    log.info("开始重建商铺缓存，id={}", id);
                    Thread.sleep(200);
                    this.saveShop2Redis(id, 20L);
                    log.info("商铺缓存重建完成，id={}", id);
                } catch (Exception e) {
                    log.error("重建商铺缓存失败，id={}", id, e);
                } finally {
                    unLock(lockKey);
                }
            });
        }

        return shop;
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
    */

    public void saveShop2Redis(Long id, Long expireSeconds) {
        // 查询店铺数据
        Shop shop = getById(id);
        // 封装逻辑过期时间
        RedisData redisData = new RedisData();
        redisData.setData(shop);
        redisData.setExpireTime(LocalDateTime.now().plusSeconds(expireSeconds));
        // 写入redis
        stringRedisTemplate.opsForValue().set(CACHE_SHOP_KEY + id,
                JSONUtil.toJsonStr(redisData));
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public Result update(Shop shop) {
        Long id = shop.getId();
        if (id == null) {
            return Result.fail("shop not exists");
        }

        updateById(shop);

        stringRedisTemplate.delete(CACHE_SHOP_KEY + shop.getId());

        return Result.ok(shop);
    }
}
