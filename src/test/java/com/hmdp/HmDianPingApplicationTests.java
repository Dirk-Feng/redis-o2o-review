package com.hmdp;

import com.hmdp.service.impl.ShopServiceImpl;
import com.hmdp.utils.RedisWorker;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.springframework.boot.test.context.SpringBootTest;

import javax.annotation.Resource;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

@SpringBootTest
class HmDianPingApplicationTests {

    @Resource
    private ShopServiceImpl shopService;

    @Resource
    private RedisWorker redisWorker;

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
}
