package com.hmdp.service.impl;

import cn.hutool.core.util.StrUtil;
import cn.hutool.json.JSON;
import cn.hutool.json.JSONObject;
import cn.hutool.json.JSONUtil;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.hmdp.dto.Result;
import com.hmdp.entity.RedisData;
import com.hmdp.entity.Shop;
import com.hmdp.mapper.ShopMapper;
import com.hmdp.service.IShopService;
import com.baomidou.mybatisplus.extension.service.impl.ServiceImpl;
import com.hmdp.utils.CacheClient;
import io.lettuce.core.codec.ByteArrayCodec;
import io.lettuce.core.output.NestedMultiOutput;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.redis.connection.DecoratedRedisConnection;
import org.springframework.data.redis.connection.lettuce.LettuceConnection;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.serializer.StringRedisSerializer;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import javax.annotation.Resource;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import java.util.stream.Collectors;

import static com.hmdp.utils.RedisConstants.*;
import static com.hmdp.utils.SystemConstants.DEFAULT_PAGE_SIZE;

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

    // 附近商户搜索半径，单位为米
    private static final int NEARBY_SHOP_RADIUS_METERS = 5000;

    // Redis GEO 支持的纬度绝对值上限
    private static final double GEO_LATITUDE_LIMIT = 85.05112878;


    @Resource
    private StringRedisTemplate stringRedisTemplate;

    @Resource
    private CacheClient cacheClient;

    @Override
    public Result queryShopByType(Integer typeId, Integer current, Double x, Double y) {
        // 缺少任一坐标时，仍按商户类型执行原有 MySQL 分页
        if (x == null || y == null) {
            Page<Shop> shopPage = query()
                    .eq("type_id", typeId)
                    .page(new Page<>(current, DEFAULT_PAGE_SIZE));
            return Result.ok(shopPage.getRecords());
        }

        // 校验附近搜索的页码和坐标，避免执行非法 GEO 命令
        if (current == null || current < 1) {
            return Result.fail("页码必须大于 0");
        }
        if (!(Math.abs(x) <= 180 && Math.abs(y) <= GEO_LATITUDE_LIMIT)) {
            return Result.fail("经纬度超出 Redis GEO 支持范围");
        }

        // Redis 按距离返回从首页到当前页的记录，因此 COUNT 使用当前页末尾位置
        long from = (current - 1L) * DEFAULT_PAGE_SIZE;
        long end = (long) current * DEFAULT_PAGE_SIZE;
        String shopGeoKey = SHOP_GEO_KEY + typeId;
        List<?> geoResults = searchNearbyShops(shopGeoKey, x, y, end);
        if (geoResults == null || geoResults.size() <= from) {
            return Result.ok(Collections.emptyList());
        }

        // 跳过前面的页，每条 GEO 结果包含商户 ID 与距离（米）
        List<Long> shopIds = new ArrayList<>();
        Map<Long, Double> shopDistances = new HashMap<>();
        for (int index = (int) from; index < geoResults.size(); index++) {
            List<?> geoResult = (List<?>) geoResults.get(index);
            Long shopId = Long.valueOf(StringRedisSerializer.UTF_8.deserialize((byte[]) geoResult.get(0)));
            Double distance = Double.valueOf(StringRedisSerializer.UTF_8.deserialize((byte[]) geoResult.get(1)));
            shopIds.add(shopId); // 有序
            shopDistances.put(shopId, distance);
        }

        // 批量查询详情后，按 Redis 返回的 ID 顺序组装列表并填充距离
        List<Shop> shops = query()
                .in("id", shopIds)
                .eq("type_id", typeId)
                .list();
        Map<Long, Shop> shopsById = shops.stream()
                .collect(Collectors.toMap(Shop::getId, Function.identity()));
        List<Shop> nearbyShops = new ArrayList<>();
        for (Long shopId : shopIds) {
            Shop nearbyShop = shopsById.get(shopId);
            if (nearbyShop != null) {
                nearbyShop.setDistance(shopDistances.get(shopId));
                nearbyShops.add(nearbyShop);
            }
        }
        return Result.ok(nearbyShops);
    }

    // 当前 Spring Data Redis 版本没有封装 GEOSEARCH，使用 Lettuce 解码二维响应
    private List<?> searchNearbyShops(String shopGeoKey, double x, double y, long end) {
        String[] arguments = {
                shopGeoKey, "FROMLONLAT", Double.toString(x), Double.toString(y),
                "BYRADIUS", Integer.toString(NEARBY_SHOP_RADIUS_METERS), "m",
                "ASC", "COUNT", Long.toString(end), "WITHDIST"
        };
        byte[][] redisArguments = Arrays.stream(arguments)
                .map(StringRedisSerializer.UTF_8::serialize)
                .toArray(byte[][]::new);

        return stringRedisTemplate.execute(connection -> {
            // StringRedisTemplate 会包装底层连接，发送原始命令前取出 Lettuce 连接
            DecoratedRedisConnection stringConnection = (DecoratedRedisConnection) connection;
            LettuceConnection lettuceConnection = (LettuceConnection) stringConnection.getDelegate();
            return (List<?>) lettuceConnection.execute(
                    "GEOSEARCH", new NestedMultiOutput<>(ByteArrayCodec.INSTANCE), redisArguments);
        }, true);
    }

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
