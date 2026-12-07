package com.hmdp.service.impl;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.hmdp.config.MvcConfig;
import com.hmdp.config.RedissonConfig;
import com.hmdp.controller.VoucherOrderController;
import com.hmdp.entity.VoucherOrder;
import com.hmdp.utils.RedisWorker;
import lombok.extern.slf4j.Slf4j;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.mybatis.spring.annotation.MapperScan;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.SpyBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.core.io.ClassPathResource;
import org.springframework.data.redis.connection.stream.Consumer;
import org.springframework.data.redis.connection.stream.MapRecord;
import org.springframework.data.redis.connection.stream.ReadOffset;
import org.springframework.data.redis.connection.stream.RecordId;
import org.springframework.data.redis.connection.stream.StreamInfo;
import org.springframework.data.redis.connection.stream.StreamOffset;
import org.springframework.data.redis.connection.stream.StreamReadOptions;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.StreamOperations;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.MockMvc;

import java.sql.PreparedStatement;
import java.sql.Statement;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.spy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 显式运行：mvn -Dtest=VoucherOrderStreamIntegrationTest -Dseckill.stream.integration=true test
 * 使用 dev 数据源和已有 stream.orders/g1；运行前必须停止应用，确保没有其他 c1 消费者。
 * 只创建专用测试券，不重建 Stream，不覆盖已有库存；保留测试数据用于复查日志和一致性。
 */
@Slf4j
@EnabledIfSystemProperty(named = "seckill.stream.integration", matches = "true")
@SpringBootTest(classes = VoucherOrderStreamIntegrationTest.TestConfig.class)
@AutoConfigureMockMvc
@DirtiesContext
class VoucherOrderStreamIntegrationTest {
    @Configuration
    @EnableAutoConfiguration
    @MapperScan("com.hmdp.mapper")
    @Import({RedissonConfig.class, SeckillVoucherServiceImpl.class, RedisWorker.class,
            VoucherOrderController.class, MvcConfig.class})
    static class TestConfig {
        @Bean
        TestVoucherOrderService voucherOrderService() {
            return new TestVoucherOrderService();
        }
    }

    static class TestVoucherOrderService extends VoucherOrderServiceImpl {
        @Override
        public void startConsumer() {
            // 测试先创建一条 c1 Pending 消息，再手动启动，验证启动恢复。
        }

        public void startTestConsumer() {
            super.startConsumer();
        }
    }

    @Autowired
    private JdbcTemplate database;
    @Autowired
    private StringRedisTemplate redis;
    @Autowired
    private MockMvc http;
    @Autowired
    private ObjectMapper json;
    @SpyBean
    private TestVoucherOrderService orderService;

    @Test
    void verifiesStreamOrderingPendingRecoveryAndFinalConsistency() throws Exception {
        // 仅在既有队列无积压时测试，防止消费者误处理历史业务消息。
        StreamInfo.XInfoGroup orderGroup = redis.opsForStream().groups("stream.orders").stream()
                .filter(group -> "g1".equals(group.groupName())).findFirst()
                .orElseThrow(() -> new IllegalStateException("请先创建 g1，测试不会创建消费者组"));
        assertEquals(0L, orderGroup.pendingCount().longValue(), "已有 Pending，停止测试");
        StreamInfo.XInfoStream orderStreamInfo = redis.opsForStream().info("stream.orders");
        if (orderStreamInfo.streamLength() > 0) {
            assertEquals(orderStreamInfo.lastEntryId(), orderGroup.lastDeliveredId(), "已有未消费消息，停止测试");
        }
        log.info("TEST 数据库订单索引={}", database.queryForList("SHOW INDEX FROM tb_voucher_order"));
        for (Map<String, Object> voucher : database.queryForList("SELECT voucher_id, stock FROM tb_seckill_voucher")) {
            Object existingVoucherId = voucher.get("voucher_id");
            log.info("TEST 已有优惠券={} MySQL库存={} Redis库存存在={} 购买资格存在={}，不自动初始化历史券",
                    existingVoucherId, voucher.get("stock"), redis.hasKey("seckill:stock:" + existingVoucherId),
                    redis.hasKey("seckill:order:" + existingVoucherId));
        }

        long initialStreamSize = redis.opsForStream().size("stream.orders");
        long voucherId = createTestVoucher();
        long firstUserId = ThreadLocalRandom.current().nextLong(1000000000000L, 2000000000000L);
        // 使用接近 Long 上限的真实消息，验证 Lua、Stream 和 MySQL 均未损失精度。
        long startupOrderId = Long.MAX_VALUE - ThreadLocalRandom.current().nextInt(1000000);
        assertNull(orderService.getById(startupOrderId));
        String stockKey = "seckill:stock:" + voucherId;
        assertFalse(Boolean.TRUE.equals(redis.hasKey("seckill:order:" + voucherId)));
        assertTrue(Boolean.TRUE.equals(redis.opsForValue().setIfAbsent(stockKey, "3")));
        log.info("TEST 专用优惠券={} 初始库存=3，SET NX 成功", voucherId);

        DefaultRedisScript<Long> seckillScript = new DefaultRedisScript<>();
        seckillScript.setLocation(new ClassPathResource("seckill.lua"));
        seckillScript.setResultType(Long.class);
        assertEquals(Long.valueOf(0), redis.execute(seckillScript, Collections.emptyList(),
                Long.toString(voucherId), Long.toString(firstUserId), Long.toString(startupOrderId)));
        List<MapRecord<String, Object, Object>> startupMessages = redis.opsForStream().read(
                Consumer.from("g1", "c1"), StreamReadOptions.empty().count(1),
                StreamOffset.create("stream.orders", ReadOffset.lastConsumed()));
        assertNotNull(startupMessages);
        assertEquals(1, startupMessages.size());
        assertEquals(Long.toString(startupOrderId), startupMessages.get(0).getValue().get("orderId"));
        assertEquals(1L, pendingCount());
        log.info("TEST 模拟上次进程退出，启动前 PEL=1 streamMessageId={} orderId={}",
                startupMessages.get(0).getId(), startupOrderId);

        // 首笔订单真实提交后，让一次 ACK 在发送前失败，验证同一 Pending 消息重试的幂等性。
        AtomicBoolean ackFailureInjected = new AtomicBoolean();
        StreamOperations<String, Object, Object> consumerStream = spy(redis.opsForStream());
        StringRedisTemplate consumerRedis = spy(redis);
        doReturn(consumerStream).when(consumerRedis).opsForStream();
        ReflectionTestUtils.setField(orderService, "stringRedisTemplate", consumerRedis);
        doAnswer(invocation -> {
            RecordId streamMessageId = invocation.getArgument(2);
            if (startupMessages.get(0).getId().equals(streamMessageId)
                    && ackFailureInjected.compareAndSet(false, true)) {
                assertNotNull(orderService.getById(startupOrderId), "ACK 前必须已提交事务");
                assertEquals(1L, pendingCount());
                log.info("TEST 注入提交后 ACK 失败 streamMessageId={} orderId={}", streamMessageId, startupOrderId);
                throw new IllegalStateException("TASK07 测试：模拟事务提交后 ACK 连接失败");
            }
            return invocation.callRealMethod();
        }).when(consumerStream).acknowledge(eq("stream.orders"), eq("g1"), any(RecordId.class));

        // 在真实事务已扣 MySQL 库存、尚未 INSERT 时抛出两次异常，覆盖回滚和 Pending 等待重试。
        AtomicInteger failedSaveAttempts = new AtomicInteger();
        CountDownLatch pendingRetryFailed = new CountDownLatch(1);
        doAnswer(invocation -> {
            VoucherOrder order = invocation.getArgument(0);
            if (order.getVoucherId().equals(voucherId) && order.getUserId().equals(firstUserId + 1)) {
                int saveAttempt = failedSaveAttempts.incrementAndGet();
                if (saveAttempt <= 2) {
                    assertEquals(1L, pendingCount());
                    log.info("TEST 注入可恢复 INSERT 异常 attempt={} PEL=1 orderId={}", saveAttempt, order.getId());
                    if (saveAttempt == 2) {
                        pendingRetryFailed.countDown();
                    }
                    throw new IllegalStateException("TASK07 测试：模拟可恢复的数据库 INSERT 失败");
                }
            }
            return invocation.callRealMethod();
        }).when(orderService).save(any(VoucherOrder.class));

        orderService.startTestConsumer();
        await("启动 Pending 提交并 ACK", () -> orderService.getById(startupOrderId) != null && pendingCount() == 0);
        assertTrue(ackFailureInjected.get());
        assertEquals(2, mysqlStock(voucherId));

        String secondToken = createTestLogin(firstUserId + 1);
        String thirdToken = createTestLogin(firstUserId + 2);
        String fourthToken = createTestLogin(firstUserId + 3);
        try {
            JsonNode acceptedOrder = requestSeckill(voucherId, secondToken);
            assertTrue(acceptedOrder.get("success").asBoolean());
            long secondOrderId = acceptedOrder.get("data").asLong();
            assertTrue(pendingRetryFailed.await(10, TimeUnit.SECONDS), "未进入 Pending 重试");
            assertEquals(1L, pendingCount());
            assertNull(orderService.getById(secondOrderId));
            assertEquals(2, mysqlStock(voucherId), "失败事务必须回滚 MySQL 预扣库存");
            await("恢复异常并 ACK", () -> orderService.getById(secondOrderId) != null && pendingCount() == 0);
            assertEquals(3, failedSaveAttempts.get());
            assertEquals(1, mysqlStock(voucherId));

            long sizeBeforeRejection = redis.opsForStream().size("stream.orders");
            JsonNode duplicatePurchase = requestSeckill(voucherId, secondToken);
            assertFalse(duplicatePurchase.get("success").asBoolean());
            assertEquals("不允许重复下单", duplicatePurchase.get("errorMsg").asText());
            assertEquals(sizeBeforeRejection, redis.opsForStream().size("stream.orders").longValue());

            JsonNode lastOrder = requestSeckill(voucherId, thirdToken);
            assertTrue(lastOrder.get("success").asBoolean());
            long lastOrderId = lastOrder.get("data").asLong();
            await("最后库存下单并 ACK", () -> orderService.getById(lastOrderId) != null && pendingCount() == 0);
            long sizeBeforeSoldOut = redis.opsForStream().size("stream.orders");
            JsonNode soldOut = requestSeckill(voucherId, fourthToken);
            assertFalse(soldOut.get("success").asBoolean());
            assertEquals("库存不足或未初始化", soldOut.get("errorMsg").asText());
            assertEquals(sizeBeforeSoldOut, redis.opsForStream().size("stream.orders").longValue());

            // 模拟提交后再次投递同一业务订单：新 Stream ID，相同 orderId，不得再次扣库存。
            Map<String, String> duplicateFields = new HashMap<>();
            duplicateFields.put("orderId", Long.toString(secondOrderId));
            duplicateFields.put("userId", Long.toString(firstUserId + 1));
            duplicateFields.put("voucherId", Long.toString(voucherId));
            org.springframework.data.redis.connection.stream.RecordId replayMessageId =
                    redis.opsForStream().add("stream.orders", duplicateFields);
            await("重复订单 ACK", () -> replayMessageId.getValue().equals(redis.opsForStream()
                    .groups("stream.orders").get(0).lastDeliveredId()) && pendingCount() == 0);

            // 业务冲突仍应报错，不能按幂等成功处理。
            assertThrows(IllegalStateException.class, () -> orderService.createVoucherOrder(new VoucherOrder()
                    .setId(secondOrderId).setUserId(firstUserId + 99).setVoucherId(voucherId)));
            assertThrows(IllegalStateException.class, () -> orderService.createVoucherOrder(new VoucherOrder()
                    .setId(startupOrderId - 1).setUserId(firstUserId + 1).setVoucherId(voucherId)));
            assertThrows(IllegalStateException.class, () -> orderService.createVoucherOrder(new VoucherOrder()
                    .setId(startupOrderId - 2).setUserId(firstUserId + 99).setVoucherId(voucherId)));

            assertEquals("0", redis.opsForValue().get(stockKey));
            assertEquals(0, mysqlStock(voucherId));
            assertEquals(3, database.queryForObject(
                    "SELECT COUNT(*) FROM tb_voucher_order WHERE voucher_id = ?", Integer.class, voucherId).intValue());
            assertEquals(3L, redis.opsForSet().size("seckill:order:" + voucherId).longValue());
            assertEquals(initialStreamSize + 4, redis.opsForStream().size("stream.orders").longValue());
            assertEquals(0L, pendingCount());
            log.info("TEST 验收通过 voucherId={} Redis库存=0 MySQL库存=0 订单数=3 资格数=3 新增消息=4 PEL=0",
                    voucherId);
        } finally {
            // 只删除本测试创建的临时登录态；保留专用券、订单和 Stream 消息供人工复核。
            redis.delete("login:token:" + secondToken);
            redis.delete("login:token:" + thirdToken);
            redis.delete("login:token:" + fourthToken);
        }
    }

    private long createTestVoucher() {
        GeneratedKeyHolder voucherKey = new GeneratedKeyHolder();
        database.update(connection -> {
            PreparedStatement insertVoucher = connection.prepareStatement(
                    "INSERT INTO tb_voucher (title, pay_value, actual_value, type) VALUES (?, 100, 100, 1)",
                    Statement.RETURN_GENERATED_KEYS);
            insertVoucher.setString(1, "TASK07-Stream-" + UUID.randomUUID());
            return insertVoucher;
        }, voucherKey);
        long voucherId = voucherKey.getKey().longValue();
        database.update("INSERT INTO tb_seckill_voucher (voucher_id, stock, begin_time, end_time) VALUES (?, 3, ?, ?)",
                voucherId, Timestamp.valueOf(LocalDateTime.now().minusHours(1)),
                Timestamp.valueOf(LocalDateTime.now().plusHours(1)));
        return voucherId;
    }

    private String createTestLogin(long userId) {
        String token = "task07-" + UUID.randomUUID();
        redis.opsForHash().put("login:token:" + token, "id", Long.toString(userId));
        redis.expire("login:token:" + token, Duration.ofMinutes(5));
        return token;
    }

    private JsonNode requestSeckill(long voucherId, String token) throws Exception {
        return json.readTree(http.perform(post("/voucher-order/seckill/" + voucherId)
                .header("authorization", token)).andExpect(status().isOk())
                .andReturn().getResponse().getContentAsByteArray());
    }

    private long pendingCount() {
        return redis.opsForStream().pending("stream.orders", "g1").getTotalPendingMessages();
    }

    private int mysqlStock(long voucherId) {
        return database.queryForObject("SELECT stock FROM tb_seckill_voucher WHERE voucher_id = ?",
                Integer.class, voucherId);
    }

    private void await(String expectedState, BooleanSupplier condition) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(15);
        while (System.nanoTime() < deadline) {
            if (condition.getAsBoolean()) {
                return;
            }
            Thread.sleep(50);
        }
        fail("等待超时: " + expectedState);
    }
}
