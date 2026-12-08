package com.hmdp.service.impl;

import com.baomidou.mybatisplus.extension.service.impl.ServiceImpl;
import com.hmdp.dto.Result;
import com.hmdp.entity.SeckillVoucher;
import com.hmdp.entity.VoucherOrder;
import com.hmdp.mapper.VoucherOrderMapper;
import com.hmdp.service.ISeckillVoucherService;
import com.hmdp.service.IVoucherOrderService;
import com.hmdp.utils.RedisWorker;
import com.hmdp.utils.UserHolder;
import io.lettuce.core.RedisCommandExecutionException;
import lombok.extern.slf4j.Slf4j;
import org.redisson.api.RLock;
import org.redisson.api.RedissonClient;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.io.ClassPathResource;
import org.springframework.data.redis.connection.stream.Consumer;
import org.springframework.data.redis.connection.stream.MapRecord;
import org.springframework.data.redis.connection.stream.ReadOffset;
import org.springframework.data.redis.connection.stream.StreamOffset;
import org.springframework.data.redis.connection.stream.StreamReadOptions;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import javax.annotation.PostConstruct;
import javax.annotation.PreDestroy;
import javax.annotation.Resource;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

@Slf4j
@Service
public class VoucherOrderServiceImpl extends ServiceImpl<VoucherOrderMapper, VoucherOrder> implements IVoucherOrderService {
    // 保存秒杀订单消息；应用启动时确保消费组存在，退出时保留 Stream 和消费组。
    private static final String ORDER_STREAM_KEY = "stream.orders";
    private static final String ORDER_CONSUMER_GROUP = "g1";
    // 当前版本只有一个实例、一个消费者，恢复时只读取 c1 自己的 Pending List。
    private static final String ORDER_CONSUMER_NAME = "c1";
    // 读取新消息最多阻塞两秒；失败重试间隔一秒，避免异常期间 CPU 空转。
    private static final Duration STREAM_READ_TIMEOUT = Duration.ofSeconds(2);
    private static final long PENDING_RETRY_INTERVAL_MILLIS = 1000L;

    // Redis 原子执行资格判断、库存预扣和 Stream 消息写入。
    private static final DefaultRedisScript<Long> SECKILL_SCRIPT = new DefaultRedisScript<>();
    static {
        SECKILL_SCRIPT.setLocation(new ClassPathResource("seckill.lua"));
        SECKILL_SCRIPT.setResultType(Long.class);
    }
    // 使用单线程消费订单，线程名用于区分后台日志和请求日志。
    private final ExecutorService seckillOrderExecutor =
            Executors.newSingleThreadExecutor(r -> new Thread(r, "voucher-order-consumer"));

    // 关闭时停止读取和重试；未 ACK 的消息留在 Redis 中，供下次启动恢复。
    private volatile boolean consumerRunning;

    @Resource
    private ISeckillVoucherService seckillVoucherService;
    @Resource
    private RedisWorker redisWorker;
    @Resource
    private StringRedisTemplate stringRedisTemplate;
    // 延迟获取自身的 Spring 代理，避免初始化时的循环依赖。
    @Autowired
    private ObjectProvider<IVoucherOrderService> orderServiceProvider;
    @Resource
    private RedissonClient redissonClient;

    // 启动时先恢复历史 Pending 消息，再阻塞读取新消息。
    @PostConstruct
    public void startConsumer() {
        initializeOrderConsumerGroup();
        consumerRunning = true;
        // 在启动时绑定当前服务实例；后台线程不共享请求线程的用户上下文。
        Runnable seckillOrderConsumer = this::consumeSeckillOrders;
        seckillOrderExecutor.submit(seckillOrderConsumer);
    }

    private void initializeOrderConsumerGroup() {
        try {
            // MKSTREAM 在 Stream 不存在时创建空 Stream；新组从 0 开始，避免跳过已有订单。
            stringRedisTemplate.execute((RedisCallback<String>) connection ->
                    connection.streamCommands().xGroupCreate(
                            stringRedisTemplate.getStringSerializer().serialize(ORDER_STREAM_KEY),
                            ORDER_CONSUMER_GROUP,
                            ReadOffset.from("0"),
                            true));
            log.info("已创建秒杀订单消费组 stream={} group={}", ORDER_STREAM_KEY, ORDER_CONSUMER_GROUP);
        } catch (RuntimeException startupFailure) {
            // 创建命令由 Redis 原子执行；仅 BUSYGROUP 表示已有组，可以保留进度继续消费。
            for (Throwable cause = startupFailure; cause != null; cause = cause.getCause()) {
                if (cause instanceof RedisCommandExecutionException
                        && cause.getMessage() != null && cause.getMessage().startsWith("BUSYGROUP ")) {
                    log.info("沿用秒杀订单消费组 stream={} group={}", ORDER_STREAM_KEY, ORDER_CONSUMER_GROUP);
                    return;
                }
            }
            throw new IllegalStateException("初始化秒杀消费组失败: " + ORDER_STREAM_KEY + "/" + ORDER_CONSUMER_GROUP,
                    startupFailure);
        }
    }

    private void consumeSeckillOrders() {
        handlePendingList();
        while (consumerRunning && !Thread.currentThread().isInterrupted()) {
            try {
                // 对应 XREADGROUP GROUP g1 c1 COUNT 1 BLOCK 2000 STREAMS stream.orders >。
                List<MapRecord<String, Object, Object>> orderMessages = stringRedisTemplate.opsForStream().read(
                        Consumer.from(ORDER_CONSUMER_GROUP, ORDER_CONSUMER_NAME),
                        StreamReadOptions.empty().count(1).block(STREAM_READ_TIMEOUT),
                        StreamOffset.create(ORDER_STREAM_KEY, ReadOffset.lastConsumed()));
                if (orderMessages == null || orderMessages.isEmpty()) {
                    continue;
                }
                processOrderMessage(orderMessages.get(0));
            } catch (Exception e) {
                if (!consumerRunning || Thread.currentThread().isInterrupted()) {
                    return;
                }
                log.error("Stream 正常消费失败，进入 Pending List 异常恢复", e);
                handlePendingList();
            }
        }
    }

    private void handlePendingList() {
        log.info("检查消费者={} 的 Pending List，进入异常恢复", ORDER_CONSUMER_NAME);
        while (consumerRunning && !Thread.currentThread().isInterrupted()) {
            try {
                // 0 表示读取 c1 自己尚未 ACK 的消息；不阻塞，不接管其他消费者的消息。
                List<MapRecord<String, Object, Object>> pendingMessages = stringRedisTemplate.opsForStream().read(
                        Consumer.from(ORDER_CONSUMER_GROUP, ORDER_CONSUMER_NAME),
                        StreamReadOptions.empty().count(1),
                        StreamOffset.create(ORDER_STREAM_KEY, ReadOffset.from("0")));
                if (pendingMessages == null || pendingMessages.isEmpty()) {
                    log.info("Pending List 处理完毕，恢复正常消费");
                    return;
                }
                log.info("重新处理 Pending 消息 streamMessageId={}", pendingMessages.get(0).getId());
                processOrderMessage(pendingMessages.get(0));
            } catch (Exception e) {
                if (!consumerRunning || Thread.currentThread().isInterrupted()) {
                    return;
                }
                log.error("Pending 消息处理失败，等待后继续重试", e);
                try {
                    Thread.sleep(PENDING_RETRY_INTERVAL_MILLIS);
                } catch (InterruptedException interruptedException) {
                    Thread.currentThread().interrupt();
                    return;
                }
            }
        }
    }

    private void processOrderMessage(MapRecord<String, Object, Object> orderMessage) {
        String streamMessageId = orderMessage.getId().getValue();
        Map<Object, Object> orderFields = orderMessage.getValue();
        // Stream 字段名是 orderId，实体主键是 id；直接按字符串转 Long，保留大整数精度。
        VoucherOrder order = new VoucherOrder()
                .setId(Long.valueOf((String) orderFields.get("orderId")))
                .setUserId(Long.valueOf((String) orderFields.get("userId")))
                .setVoucherId(Long.valueOf((String) orderFields.get("voucherId")));
        log.info("消费者读取 Stream 消息 streamMessageId={} orderId={} 用户={} 优惠券={}",
                streamMessageId, order.getId(), order.getUserId(), order.getVoucherId());

        // 代理方法正常返回时事务已提交；失败必须向外抛出，保留 Pending 消息。
        handleVoucherOrder(order);
        log.info("MySQL 订单事务已提交 streamMessageId={} orderId={}", streamMessageId, order.getId());

        // ACK 使用 Stream 消息 ID，不能使用业务订单 ID。
        Long acknowledgedCount = stringRedisTemplate.opsForStream().acknowledge(
                ORDER_STREAM_KEY, ORDER_CONSUMER_GROUP, orderMessage.getId());
        log.info("XACK streamMessageId={} orderId={} 确认数量={}",
                streamMessageId, order.getId(), acknowledgedCount);
        if (acknowledgedCount == null || acknowledgedCount != 1L) {
            throw new IllegalStateException("XACK 未确认当前消息: " + streamMessageId);
        }
    }

    private void handleVoucherOrder(VoucherOrder order) {
        // 后台线程没有请求线程的用户上下文，必须从订单中获取用户 ID。
        Long userId = order.getUserId();
        RLock userOrderLock = redissonClient.getLock("lock:order:" + userId);
        // 不等待锁；失败时抛出异常，交给 Pending List 重试，不能误 ACK。
        boolean isLockAcquired = userOrderLock.tryLock();
        if (!isLockAcquired) {
            throw new IllegalStateException("获取用户下单锁失败: " + order.getId());
        }
        try {
            // 不能使用 this 调用事务方法；从容器获取代理后调用，事务结束后再释放锁。
            orderServiceProvider.getObject().createVoucherOrder(order);
        } finally {
            userOrderLock.unlock();
        }
    }

    @Override
    @Transactional
    public void createVoucherOrder(VoucherOrder order) {
        // 同一笔订单提交后 ACK 失败时，会再次投递，只有业务身份完全匹配才视为已完成。
        VoucherOrder existingOrder = getById(order.getId());
        if (existingOrder != null) {
            if (order.getUserId().equals(existingOrder.getUserId())
                    && order.getVoucherId().equals(existingOrder.getVoucherId())) {
                log.info("订单已持久化，跳过重复扣库存 orderId={}", order.getId());
                return;
            }
            throw new IllegalStateException("订单 ID 对应的用户或优惠券不一致: " + order.getId());
        }

        // 不同订单 ID 的重复购买属于业务冲突，必须保留 Pending，不能直接 ACK。
        int existingOrderCount = query()
                .eq("user_id", order.getUserId())
                .eq("voucher_id", order.getVoucherId())
                .count();
        if (existingOrderCount > 0) {
            throw new IllegalStateException("数据库中用户已购买: " + order.getId());
        }

        // 条件更新防止 MySQL 库存被扣成负数。
        boolean stockUpdated = seckillVoucherService.update()
                .setSql("stock = stock - 1")
                .eq("voucher_id", order.getVoucherId())
                .gt("stock", 0)
                .update();
        log.info("MySQL 库存扣减结果={} 订单={}", stockUpdated, order.getId());
        if (!stockUpdated) {
            throw new IllegalStateException("MySQL 库存不足: " + order.getId());
        }

        boolean orderSaved = save(order);
        log.info("MySQL 订单创建结果={} 订单={}", orderSaved, order.getId());
        // 抛出异常使事务回滚，保证库存扣减和订单插入的一致性。
        if (!orderSaved) {
            throw new IllegalStateException("订单创建失败: " + order.getId());
        }
    }

    @PreDestroy
    public void stopConsumer() {
        // 只停止本地线程；消费组保留读取进度，未确认消息由同名消费者在重启后恢复。
        consumerRunning = false;
        seckillOrderExecutor.shutdownNow();
    }

    @Override
    public Result seckillVoucher(Long voucherId) {
        // 校验用户和秒杀活动时间。
        if (UserHolder.getUser() == null) {
            return Result.fail("请先登录");
        }
        if (voucherId == null) {
            return Result.fail("优惠券 ID 不能为空");
        }
        Long userId = UserHolder.getUser().getId();
        log.info("请求线程={} 用户={} 优惠券={}", Thread.currentThread().getName(), userId, voucherId);
        SeckillVoucher voucher = seckillVoucherService.getById(voucherId);
        if (voucher == null) {
            return Result.fail("秒杀优惠券不存在");
        }
        LocalDateTime now = LocalDateTime.now();
        if (voucher.getBeginTime() == null || voucher.getEndTime() == null) {
            return Result.fail("秒杀时间配置不完整");
        }
        if (now.isBefore(voucher.getBeginTime())) {
            return Result.fail("秒杀尚未开始");
        }
        if (!now.isBefore(voucher.getEndTime())) {
            return Result.fail("秒杀已经结束");
        }

        // 提前生成业务订单 ID，以字符串传入 Lua，避免 Lua 浮点数损失 Long 精度。
        long orderId = redisWorker.nextId("order");
        log.info("请求线程={} 执行 Lua orderId={} 用户={} 优惠券={}",
                Thread.currentThread().getName(), orderId, userId, voucherId);
        // 与课程一致：不传 KEYS，由 Lua 拼接 Key，并在取得资格时直接写入 Stream。
        Long seckillResult = stringRedisTemplate.execute(
                SECKILL_SCRIPT,
                Collections.emptyList(),
                voucherId.toString(),
                userId.toString(),
                Long.toString(orderId));
        log.info("Lua 秒杀结果={} orderId={} 用户={} 优惠券={}", seckillResult, orderId, userId, voucherId);
        if (seckillResult == null) {
            throw new IllegalStateException("Lua 返回空结果");
        }
        if (seckillResult == 1) {
            return Result.fail("库存不足或未初始化");
        }
        if (seckillResult == 2) {
            return Result.fail("不允许重复下单");
        }
        if (seckillResult != 0) {
            throw new IllegalStateException("未知 Lua 结果: " + seckillResult);
        }
        // 成功表示资格已获得且消息已写入 Stream，不代表 MySQL 已完成持久化。
        log.info("抢购成功，订单消息已写入 Stream，返回 orderId={}", orderId);
        return Result.ok(orderId);
    }
}
