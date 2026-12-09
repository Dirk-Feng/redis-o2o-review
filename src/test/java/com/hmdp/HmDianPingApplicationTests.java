package com.hmdp;

import com.hmdp.entity.Shop;
import com.hmdp.service.impl.ShopServiceImpl;
import com.hmdp.utils.RedisWorker;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.data.geo.Point;
import org.springframework.data.redis.connection.RedisGeoCommands.GeoLocation;
import org.springframework.data.redis.core.GeoOperations;
import org.springframework.data.redis.core.StringRedisTemplate;

import javax.annotation.Resource;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import static com.hmdp.utils.RedisConstants.SHOP_GEO_KEY;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

@SpringBootTest
class HmDianPingApplicationTests {

    @Resource
    private ShopServiceImpl shopService;

    @Resource
    private RedisWorker redisWorker;

    @Resource
    private StringRedisTemplate stringRedisTemplate;

    private ExecutorService executorService = Executors.newFixedThreadPool(10);

    @Test
    void testIdWoker() {

    }

    // 手动执行：mvn "-Dtest=HmDianPingApplicationTests" "-Dshop.preheat=true" test
    @Test
    @EnabledIfSystemProperty(named = "shop.preheat", matches = "true")
    void preheatShop() {
        shopService.saveShop2Redis(1L, 20L);
    }

    // 手动执行：mvn "-Dtest=HmDianPingApplicationTests#loadShopData" "-Dshop.geo.load=true" test
    @Test
    @EnabledIfSystemProperty(named = "shop.geo.load", matches = "true")
    void loadShopData() {
        // 读取坐标并按类型分组，x 是经度，y 是纬度
        List<Shop> shops = shopService.query().select("id", "type_id", "x", "y").list();
        Map<Long, List<GeoLocation<String>>> shopLocationsByType = new LinkedHashMap<>();
        int skippedShopCount = 0;
        for (Shop shop : shops) {
            Double longitude = shop.getX();
            Double latitude = shop.getY();
            if (shop.getTypeId() == null || longitude == null || latitude == null
                    || !(Math.abs(longitude) <= 180 && Math.abs(latitude) <= 85.05112878)) {
                skippedShopCount++;
                continue;
            }

            GeoLocation<String> shopLocation = new GeoLocation<>(
                    shop.getId().toString(), new Point(longitude, latitude));
            shopLocationsByType.computeIfAbsent(shop.getTypeId(), typeId -> new ArrayList<>())
                    .add(shopLocation);
        }

        // 每个类型批量写一次，再用 GEOPOS 逐项验证坐标
        GeoOperations<String, String> shopGeoOperations = stringRedisTemplate.opsForGeo();
        for (Map.Entry<Long, List<GeoLocation<String>>> shopType : shopLocationsByType.entrySet()) {
            String shopGeoKey = SHOP_GEO_KEY + shopType.getKey();
            List<GeoLocation<String>> shopLocations = shopType.getValue();
            Long addedShopCount = shopGeoOperations.add(shopGeoKey, shopLocations);
            String[] shopIds = shopLocations.stream()
                    .map(GeoLocation::getName)
                    .toArray(String[]::new);
            List<Point> savedPositions = shopGeoOperations.position(shopGeoKey, shopIds);
            assertNotNull(savedPositions);
            assertEquals(shopLocations.size(), savedPositions.size());
            for (int index = 0; index < shopLocations.size(); index++) {
                Point expected = shopLocations.get(index).getPoint();
                Point actual = savedPositions.get(index);
                assertNotNull(actual, "商户坐标缺失，ID=" + shopIds[index]);
                // Redis GEO 编码会产生微小精度误差
                assertEquals(expected.getX(), actual.getX(), 0.00001);
                assertEquals(expected.getY(), actual.getY(), 0.00001);
            }

            System.out.printf("GEO %s: 已写入并验证 %d 个坐标，其中新增 %d 个成员%n",
                    shopGeoKey, savedPositions.size(), addedShopCount);
        }
        System.out.printf("GEO: MySQL 共 %d 个商户，已跳过 %d 条无效记录%n", shops.size(), skippedShopCount);
    }

}
