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
import lombok.extern.slf4j.Slf4j;
import org.redisson.api.RLock;
import org.redisson.api.RedissonClient;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.io.ClassPathResource;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import javax.annotation.PostConstruct;
import javax.annotation.PreDestroy;
import javax.annotation.Resource;
import java.time.LocalDateTime;
import java.util.Collections;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

@Slf4j
@Service
public class VoucherOrderServiceImpl extends ServiceImpl<VoucherOrderMapper, VoucherOrder> implements IVoucherOrderService {
    // 内存队列最多保存的待处理秒杀订单数量。
    private static final int SECKILL_ORDER_QUEUE_CAPACITY = 1024 * 1024;

    // Redis 原子执行脚本中的资格判断和库存预扣。
    private static final DefaultRedisScript<Long> SECKILL_SCRIPT = new DefaultRedisScript<>();
    static {
        SECKILL_SCRIPT.setLocation(new ClassPathResource("seckill.lua"));
        SECKILL_SCRIPT.setResultType(Long.class);
    }
    // 保存已获得资格、等待写入 MySQL 的订单；进程退出时未处理订单会丢失。
    private final BlockingQueue<VoucherOrder> seckillOrderQueue =
            new ArrayBlockingQueue<>(SECKILL_ORDER_QUEUE_CAPACITY);

    // 使用单线程消费订单，线程名用于区分后台日志和请求日志。
    private final ExecutorService seckillOrderExecutor =
            Executors.newSingleThreadExecutor(r -> new Thread(r, "voucher-order-consumer"));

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

    // Bean 初始化后启动消费者；队列为空时 take 会等待新订单。
    @PostConstruct
    public void startConsumer() {
        seckillOrderExecutor.submit(() -> {
            while (!Thread.currentThread().isInterrupted()) {
                try {
                    VoucherOrder order = seckillOrderQueue.take();
                    log.info("消费者线程={} 取出订单={} 用户={} 优惠券={}",
                            Thread.currentThread().getName(), order.getId(), order.getUserId(), order.getVoucherId());
                    handleVoucherOrder(order);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    break;
                } catch (Exception e) {
                    log.error("后台订单处理失败，Redis 资格不会自动补偿", e);
                }
            }
        });
    }

    private void handleVoucherOrder(VoucherOrder order) {
        // 后台线程没有请求线程的用户上下文，必须从订单中获取用户 ID。
        Long userId = order.getUserId();
        RLock userOrderLock = redissonClient.getLock("lock:order:" + userId);
        // 与课程一致，不等待锁；获取失败时记录订单，当前版本不重试或补偿。
        boolean isLockAcquired = userOrderLock.tryLock();
        if (!isLockAcquired) {
            log.error("获取用户锁失败，订单未持久化 id={} 用户={} 优惠券={}；Redis 资格未补偿",
                    order.getId(), userId, order.getVoucherId());
            return;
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
        // 后台线程使用订单携带的用户 ID，不能依赖请求线程的 UserHolder。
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
        // 中断等待中的消费者；内存队列不会在关闭时持久化。
        seckillOrderExecutor.shutdownNow();
    }

    @Override
    public Result seckillVoucher(Long voucherId) {
        // 校验用户和秒杀活动时间。
        if (UserHolder.getUser() == null) {
            return Result.fail("请先登录");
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

        // 与课程一致：不传 KEYS，依次传入优惠券 ID 和用户 ID，由 Lua 拼接 Key。
        Long seckillResult = stringRedisTemplate.execute(
                SECKILL_SCRIPT,
                Collections.emptyList(),
                voucherId.toString(),
                userId.toString());
        log.info("Lua结果={} 用户={} 优惠券={}", seckillResult, userId, voucherId);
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
        log.info("Redis 预扣库存成功 用户={} 优惠券={}", userId, voucherId);
        // 将请求线程中的订单数据封装后交给消费者，不传递请求线程的用户上下文。
        long orderId = redisWorker.nextId("order");
        log.info("订单ID生成={}", orderId);
        VoucherOrder order = new VoucherOrder()
                .setId(orderId)
                .setUserId(userId)
                .setVoucherId(voucherId);
        // 队列满时明确记录并返回失败；当前方案不自动补偿 Redis 资格。
        if (!seckillOrderQueue.offer(order)) {
            log.error("队列已满，订单未入队 id={} 用户={} 优惠券={}；Redis 资格未补偿", orderId, userId, voucherId);
            return Result.fail("系统繁忙，订单未入队，请联系管理员处理抢购资格");
        }
        log.info("订单进入阻塞队列 id={}", orderId);
        // 订单 ID 表示成功入队，不表示 MySQL 已完成持久化。
        log.info("请求线程={} 准备返回订单ID={}", Thread.currentThread().getName(), orderId);
        return Result.ok(orderId);
    }
}
