# 优惠券秒杀与 Redis Stream 异步消息队列

> TASK07-EXT · 黑马点评 Redis 实战学习笔记  
> 学习日期：2026-12-07  
> 课程进度：P77  
> 知识验收：PASS

## 1. 项目背景

优惠券秒杀是典型的高并发业务场景，主要需要解决以下问题：

- 超卖：实际售出的优惠券数量超过库存。
- 一人一单：同一个用户重复购买同一张优惠券。
- 分布式并发控制：多个后端实例之间如何实现互斥。
- 秒杀性能：如何缩短 HTTP 请求的同步执行时间。
- 消息可靠性：如何避免异步订单丢失。
- 消费幂等性：如何避免同一条消息重复执行业务。
- 数据一致性：如何保证 Redis 与 MySQL 最终达到一致。

本章节并不是直接实现最终的秒杀系统，而是通过不断发现和解决问题，逐步完成技术架构的演进。

## 2. 整体技术演进路线

| 阶段 | 主要问题 | 解决方案 |
|---|---|---|
| V0.1 | 基础秒杀业务 | MySQL 同步下单 |
| V0.2 | 超卖 | MySQL 原子条件更新 |
| V0.3 | 一人一单 | synchronized 单机锁 |
| V0.4 | 多 JVM 无法共享锁 | Redis 分布式锁 |
| V0.5 | 锁误删问题 | 线程标识 + Lua 原子释放 |
| V0.6 | 锁的重入、重试、续期 | Redisson |
| V1.0 | 同步业务性能不足 | Redis Lua + BlockingQueue |
| V2.0 | Java 内存队列消息丢失 | Redis Stream |
| V2.1 | 消费过程中发生异常 | Pending List + ACK |
| V2.2 | 消息重复消费 | 消费幂等性 |
| 后续扩展 | 永久失败、跨消费者恢复 | 消息认领、失败补偿等 |

核心演进思路：

```text
基础秒杀
    ↓
解决超卖
    ↓
解决一人一单
    ↓
解决分布式锁问题
    ↓
优化分布式锁可靠性
    ↓
优化秒杀性能
    ↓
异步下单
    ↓
提升消息可靠性
    ↓
消费幂等性与最终一致性
```

---

## 3. 基础秒杀业务

最初的秒杀业务采用同步执行方式：

```text
用户发起秒杀请求
    ↓
判断秒杀活动是否有效
    ↓
判断库存是否充足
    ↓
判断用户是否已经购买
    ↓
扣减库存
    ↓
创建订单
    ↓
返回订单 ID
```

所有操作均由 HTTP 请求线程完成。

该方案实现简单，但是在并发场景下会产生超卖和重复下单问题。

### 3.1 Redis 全局订单 ID

使用 RedisWorker 生成全局唯一订单 ID。

主要组成：

```text
64 位 Long

1 位符号位 + 31 位时间戳 + 32 位序列号
```

基本实现思想：

```java
return timestamp << 32 | count;
```

其中：

- timestamp：相对于自定义起始时间的秒数。
- count：通过 Redis INCR 获得的递增序列号。
- 序列号按照业务类型及日期进行管理。

相比数据库自增主键，该方式可以在多个服务实例之间生成统一的订单 ID，但仍需保证计数器可靠性、时间戳和序列号不超出设计范围。

---

## 4. 超卖问题

### 4.1 问题产生原因

假设库存只剩下 1：

```text
线程 A：查询库存，得到 1
线程 B：查询库存，得到 1

线程 A：判断库存充足
线程 B：判断库存充足

线程 A：扣减库存
线程 B：扣减库存
```

如果库存判断和扣减是两个独立操作，就可能发生超卖。

Java 中读取到的库存只是查询时的快照，不代表执行更新时库存仍然充足。

### 4.2 MySQL 原子条件更新

使用以下 SQL：

```sql
UPDATE tb_seckill_voucher
SET stock = stock - 1
WHERE voucher_id = ?
AND stock > 0;
```

对应 MyBatis-Plus：

```java
boolean stockUpdated = seckillVoucherService.update()
        .setSql("stock = stock - 1")
        .eq("voucher_id", voucherId)
        .gt("stock", 0)
        .update();
```

库存判断直接放入 UPDATE 的 WHERE 条件中。

MySQL 在执行并发更新时，通过 InnoDB 的锁机制保证更新安全。

当库存已经被其他线程扣减为 0，当前线程无法满足更新条件，更新失败。

这是一种乐观并发控制思路，不需要在 Java 层为所有库存扣减操作额外加锁。

### 3 个需要区分的概念

- Java 查询库存：提前过滤明显不满足条件的请求。
- MySQL 条件更新：真正防止数据库库存超卖。
- MySQL 事务：保证库存扣减与订单创建同时成功或同时回滚。

---

## 5. 一人一单问题

### 5.1 为什么查询订单数量不够？

原来的判断方式：

```java
int existingOrderCount = query()
        .eq("user_id", userId)
        .eq("voucher_id", voucherId)
        .count();
```

假设同一个用户同时发起两个请求：

```text
线程 A：查询订单数量为 0
线程 B：查询订单数量为 0

线程 A：创建订单
线程 B：创建订单
```

虽然两个线程都进行了判断，但仍然会产生重复订单。

因此需要将判断订单是否存在与创建订单的过程保护起来。

### 5.2 synchronized 单机互斥锁

```java
synchronized (userId.toString().intern()) {

    IVoucherOrderService proxy =
            (IVoucherOrderService) AopContext.currentProxy();

    return proxy.createVoucherOrder(voucherId);
}
```

以 userId 作为锁粒度：

- 同一个用户的下单请求串行执行。
- 不同用户之间可以并发执行。
- intern() 使相同字符串内容对应同一个规范化字符串对象。

这里使用的是 JVM 单机互斥锁，而不是异步锁。

### 5.3 synchronized 的局限性

如果部署两个 Spring Boot 实例：

```text
Spring Boot A：8081
Spring Boot B：8082
```

两个实例具有独立的 JVM。

即使使用相同的 userId 加锁，也无法共享 JVM 中的锁对象。

因此需要一个所有后端实例都能够访问的公共锁管理组件。

---

## 6. Redis 分布式锁

### 6.1 基本原理

利用 Redis 的 SET NX EX 命令：

```redis
SET lock:order:1001 threadIdentifier NX EX 30
```

参数含义：

- NX：只有 Key 不存在时才能设置成功。
- EX：设置锁的过期时间，避免锁永久不释放。
- threadIdentifier：记录当前锁的持有者。

所有后端实例访问同一个 Redis，从而实现跨 JVM 的互斥。

设置锁和过期时间必须在同一个原子操作中完成。

不能简单地先执行 SETNX，再单独执行 EXPIRE，否则可能在两条命令之间发生服务宕机，导致锁无法自动过期。

### 6.2 锁误删问题

假设：

```text
线程 A 获取锁
    ↓
线程 A 执行业务时间过长
    ↓
A 的锁自动过期
    ↓
线程 B 获取同一把锁
    ↓
线程 A 执行 DEL
    ↓
错误删除线程 B 的锁
```

因此释放锁之前必须判断锁是否属于当前线程。

锁持有者标识应能够区分不同客户端和线程，不能仅依靠 JVM 内部线程 ID。

### 6.3 Lua 原子释放锁

即使先判断锁归属，再删除锁，两个 Redis 命令之间仍然可能发生并发问题。

因此使用 Lua 脚本：

```lua
if redis.call('GET', KEYS[1]) == ARGV[1] then
    return redis.call('DEL', KEYS[1])
end

return 0
```

Lua 保证判断锁归属和删除锁的操作不会被其他客户端命令插入。

但是自定义 Redis 锁仍然存在以下局限：

- 获取失败后不会自动等待和重试。
- 锁能够超时释放，但是不能自动续期。
- 不支持同一线程重入。
- Redis 主从切换时可能发生锁数据丢失。

---

## 7. Redisson 分布式锁

Redisson 是 Java Redis 客户端框架，封装了分布式锁等多种高级能力。

基础使用方式：

```java
RLock userOrderLock =
        redissonClient.getLock("lock:order:" + userId);

boolean isLockAcquired = userOrderLock.tryLock();

if (!isLockAcquired) {
    return Result.fail("不许重复下单");
}

try {
    // 执行业务
} finally {
    userOrderLock.unlock();
}
```

### 7.1 可重入锁

同一个线程已经持有一把锁时，可以再次获取同一把锁。

典型场景：

```text
method1 获取锁
    ↓
method1 调用 method2
    ↓
method2 再次获取同一把锁
```

Redisson 通常使用 Redis Hash 保存锁持有者及重入次数。

```text
Key: lock:order:1001

Field: 客户端 UUID + 线程 ID
Value: 重入次数
```

执行过程：

| 操作 | 重入次数 |
|---|---:|
| 第一次获取锁 | 1 |
| 第二次获取锁 | 2 |
| 第一次 unlock | 1 |
| 第二次 unlock | 0，删除锁 |

可重入锁的意义是避免同一个线程在嵌套调用时等待自己释放锁。

锁的粒度应该根据共享资源决定，而不是根据方法数量决定。

### 7.2 可重试锁

Redisson 支持获取锁失败后的限时等待。

```java
lock.tryLock(5, TimeUnit.SECONDS);
```

内部主要使用 Redis Pub/Sub 和 Java Semaphore 实现。

执行过程：

```text
第一次尝试获取锁
    ↓ 失败
建立锁释放消息订阅
    ↓
等待订阅建立成功
    ↓
进入 while 循环
    ↓
再次尝试获取锁
    ↓ 失败
阻塞等待锁释放通知或超时
    ↓
重新尝试获取锁
```

这里存在两种不同的等待：

1. 等待订阅建立成功。
2. 等待锁释放通知。

第一种等待只需要建立订阅，不需要等待锁过期。

第二种等待的上限通常为：

```text
min(当前锁 TTL, 当前线程剩余等待时间)
```

如果中途收到锁释放通知，可以提前唤醒。

订阅成功后必须立即重新尝试获取锁，以避免锁在建立订阅之前已经释放，导致错过通知。

即使锁被释放，也不代表当前线程一定能够抢到锁，因为其他线程可能先一步获取，所以仍然需要循环。

当前项目实际使用的是无参 tryLock()，获取失败后不会等待锁释放。

### 7.3 WatchDog 自动续期

如果业务执行时间超过锁的 TTL，可能出现业务尚未结束，锁却已经过期的问题。

WatchDog 用于自动延长锁的有效期。

默认配置通常为：

- 锁有效期：30 秒。
- 大约每隔 10 秒尝试续期。

如果 Java 服务宕机，续期任务停止，锁最终自动过期。

| 方法 | 等待方式 | 锁有效期 |
|---|---|---|
| tryLock() | 不等待锁释放 | WatchDog |
| tryLock(5, TimeUnit.SECONDS) | 限时等待 | WatchDog |
| tryLock(5, 30, TimeUnit.SECONDS) | 限时等待 | 固定 30 秒 |
| lock() | 等待获取锁 | WatchDog |

显式指定 leaseTime 时，普通 RLock 不使用 WatchDog 自动续期。

### 7.4 主从一致性问题

Redis 主从复制通常是异步的。

可能出现以下情况：

```text
线程 A 在 Master 获取锁
    ↓
锁尚未复制到 Slave
    ↓
Master 宕机
    ↓
Slave 晋升为 Master
    ↓
线程 B 再次获取同一把锁
```

此时 A 和 B 都可能认为自己持有锁。

课程介绍了 MultiLock 联锁机制，通过组合多个独立 Redis 节点上的锁，降低单个节点丢失锁带来的风险。

但是 MultiLock 会增加网络开销并降低可用性，也不能简单理解为绝对一致性保证。

当前项目使用普通 RLock，并未实现 MultiLock。

---

## 8. Spring AOP 事务与锁的关系

### 8.1 为什么需要事务？

扣减数据库库存和创建订单必须作为一个整体执行。

```java
@Transactional
public void createVoucherOrder(VoucherOrder order) {
    // 扣减库存
    // 创建订单
}
```

如果扣减库存成功，但是订单创建失败，应回滚库存扣减。

### 8.2 为什么不能直接使用 this 调用？

Spring 的声明式事务通常通过 AOP 代理实现。

同一个对象内部直接调用事务方法，可能绕过 Spring 代理，导致 @Transactional 不生效。

同步秒杀阶段使用：

```java
IVoucherOrderService proxy =
        (IVoucherOrderService) AopContext.currentProxy();

proxy.createVoucherOrder(voucherId);
```

异步消费者阶段通过 ObjectProvider 延迟获取 Spring 代理：

```java
orderServiceProvider.getObject()
        .createVoucherOrder(order);
```

后台线程不能直接依赖 HTTP 请求线程中的 AopContext。

### 8.3 为什么需要先提交事务再释放锁？

正确顺序：

```text
获取锁
    ↓
通过 Spring 代理调用事务方法
    ↓
判断是否重复下单
    ↓
扣减库存
    ↓
创建订单
    ↓
提交事务
    ↓
代理方法返回
    ↓
释放锁
```

如果锁提前释放，下一个线程可能在前一笔事务尚未提交时查询订单，从而重新引发重复下单问题。

实际工程中还应通过数据库联合唯一索引提供最后一道保护：

```sql
UNIQUE (user_id, voucher_id)
```

是否已经建立该索引，需要根据项目实际数据库结构确认。

---

## 9. Redis 优化秒杀

### 9.1 同步秒杀的性能问题

此前的 HTTP 请求线程需要执行：

```text
查询优惠券
获取 Redis 分布式锁
查询 MySQL 订单
扣减 MySQL 库存
创建 MySQL 订单
提交事务
释放锁
返回订单 ID
```

所有操作都位于同步请求链路中。

即使并发安全问题已经解决，系统仍然需要等待数据库完成所有操作才能响应用户。

### 9.2 异步优化思路

将业务分为两个部分：

**HTTP 请求线程：**

- 校验秒杀活动。
- 判断用户是否具有购买资格。
- 预扣 Redis 库存。
- 生成异步订单消息。
- 返回订单 ID。

**后台消费者线程：**

- 获取订单消息。
- 扣减 MySQL 库存。
- 创建正式订单。
- 确认消息处理完成。

这样不需要让 HTTP 请求等待整个数据库事务结束。

当前实现仍然保留一次 MySQL 优惠券查询，用于活动存在性和时间校验，并不是完全脱离数据库。

### 9.3 Redis 数据结构

| Key | 类型 | 用途 |
|---|---|---|
| seckill:stock:{voucherId} | String | 剩余可抢购库存 |
| seckill:order:{voucherId} | Set | 已获得购买资格的用户 |
| stream.orders | Stream | 异步订单消息 |
| lock:order:{userId} | Hash | Redisson 用户下单锁 |

新增秒杀优惠券时，需要初始化对应的 Redis 库存。

购买资格 Set 并不代表所有用户都已经完成 MySQL 订单创建，只表示已经通过 Redis 秒杀资格判断。

---

## 10. Lua 原子秒杀脚本

当前项目的核心 Lua 脚本如下：

```lua
-- ID 保持字符串，避免 Long 大整数精度丢失
local voucherId = ARGV[1]
local userId = ARGV[2]
local orderId = ARGV[3]

-- 拼接库存和购买资格 Key
local stockKey = 'seckill:stock:' .. voucherId
local orderKey = 'seckill:order:' .. voucherId

-- 1. 判断库存
local stock = tonumber(redis.call('GET', stockKey))

if not stock or stock <= 0 then
    return 1
end

-- 2. 判断一人一单
if redis.call('SISMEMBER', orderKey, userId) == 1 then
    return 2
end

-- 3. 预扣库存并记录购买资格
redis.call('DECR', stockKey)
redis.call('SADD', orderKey, userId)

-- 4. 写入异步订单消息
redis.call(
    'XADD', 'stream.orders', '*',
    'voucherId', voucherId,
    'userId', userId,
    'orderId', orderId
)

-- 5. 返回抢购成功
return 0
```

返回值约定：

| 返回值 | 业务含义 |
|---|---|
| 0 | 抢购资格获取成功 |
| 1 | 库存不足或库存未初始化 |
| 2 | 重复下单 |

### 10.1 为什么 Lua 可以替代 Redis 资格判断阶段的锁？

之前需要加锁，是因为查询、判断和修改数据属于多个独立操作，其他线程可能插入执行。

现在整个 Lua 脚本由 Redis 原子执行：

```text
GET
    ↓
SISMEMBER
    ↓
DECR
    ↓
SADD
    ↓
XADD
```

其他客户端命令不能插入脚本的执行过程。

因此，在正常执行情况下，可以同时实现：

- 防止 Redis 库存超卖。
- 保证一人一单。
- 预扣库存与订单消息写入之间没有其他客户端命令插入。

HTTP 请求线程不再需要针对 userId 获取 Redisson 锁。

### 10.2 Lua 原子性的限制

Redis Lua 的原子执行主要指执行期间不会被其他命令插入，并不代表具备 MySQL 事务式的错误回滚能力。

例如 DECR 已经执行成功，但是后续 XADD 因异常失败，Redis 不会自动撤销已经完成的 DECR。

因此不能认为使用 Lua 就彻底解决了所有数据一致性问题。

当前脚本按照课程方式动态拼接 Key，适用于当前单节点 Redis 环境。如果未来迁移到 Redis Cluster，需要重新考虑脚本 Key 的声明和 Hash Slot 约束。

---

## 11. BlockingQueue 异步下单

最初的异步方案使用 Java 内存阻塞队列。

```java
// 保存等待异步处理的秒杀订单
private final BlockingQueue<VoucherOrder> seckillOrderQueue =
        new ArrayBlockingQueue<>(1024 * 1024);
```

执行过程：

```text
HTTP 请求线程
    ↓
执行 Lua，预扣库存
    ↓
创建 VoucherOrder 对象
    ↓
放入 BlockingQueue
    ↓
返回订单 ID

----------------------------

后台消费者线程
    ↓
BlockingQueue.take()
    ↓
执行 MySQL 下单事务
```

take() 在队列为空时会阻塞，不需要不断轮询。

### 11.1 为什么不能继续使用 UserHolder？

UserHolder 使用 ThreadLocal 保存当前登录用户。

ThreadLocal 数据属于当前线程。

HTTP 请求线程与后台消费者线程是不同线程，因此消费者无法直接获得请求线程中的用户信息。

必须将以下数据提前封装并通过消息传递：

- userId
- voucherId
- orderId

### 11.2 BlockingQueue 的局限性

- 队列保存在 JVM 内存中，服务宕机会导致消息丢失。
- 队列容量有限，可能出现入队失败。
- 没有内置的消息确认机制。
- 没有内置的失败消息恢复机制。
- Redis 预扣库存与 Java 入队不是同一次原子操作。

例如：

```text
Redis 预扣库存成功
    ↓
Java 尚未将订单放入队列
    ↓
Java 服务宕机
```

Redis 已经记录购买资格，但是订单消息丢失，MySQL 无法完成下单。

因此引入 Redis Stream。

---

## 12. Redis Stream 消息队列

### 12.1 Stream 的基本结构

Stream 是 Redis 提供的支持持久保存消息、消费者组、消息确认与待确认消息恢复的数据结构。

创建消息：

```redis
XADD stream.orders * voucherId 7 userId 1001 orderId 123456
```

其中：

- Stream 消息 ID：Redis 用于识别消息的 ID。
- orderId：实际业务订单的 ID。

两者是不同的概念。

ACK 使用 Stream 消息 ID，MySQL 订单主键使用 orderId。

### 12.2 创建消费者组

当前项目手动执行：

```redis
XGROUP CREATE stream.orders g1 0 MKSTREAM
```

含义：

- stream.orders：消息队列名称。
- g1：消费者组。
- 0：消费者组从起始位置开始读取。
- MKSTREAM：Stream 不存在时自动创建。

当前项目采用单实例、单消费者模式：

```text
Stream：stream.orders
消费者组：g1
消费者：c1
```

### 12.3 消费者与服务器的关系

消费者是逻辑上的消息处理者，不一定对应一台服务器。

消费者可以对应：

- 一个后台线程。
- 一个独立进程。
- 一个 Spring Boot 实例中的消息处理任务。

Redis 根据消费者组名称和消费者名称区分消费者。

如果多个服务实例都使用 c1，Redis 会将它们视为同一个逻辑消费者。

---

## 13. Pending List 与 ACK

### 13.1 Pending List 是什么？

PEL（Pending Entries List）记录已经交付给消费者，但是尚未 ACK 的消息。

Redis 同时维护：

- 消费者组级别的 PEL。
- 每个消费者自己的 PEL。

消费者组的 PEL 管理整个组的未确认消息。

消费者自己的 PEL 管理当前消费者负责的未确认消息。

两者是对同一批消息的不同层级索引，而不是两份独立的消息内容。

### 13.2 新消息与历史消息

读取尚未交付给消费者组的新消息：

```redis
XREADGROUP GROUP g1 c1 COUNT 1 BLOCK 2000 STREAMS stream.orders >
```

读取当前消费者自己的未确认历史消息：

```redis
XREADGROUP GROUP g1 c1 COUNT 1 STREAMS stream.orders 0
```

| 参数 | 作用 |
|---|---|
| > | 读取尚未交付给当前消费者组的新消息 |
| 0 | 读取当前消费者自己的待确认历史消息 |
| COUNT 1 | 每次最多读取一条消息 |
| BLOCK 2000 | 无新消息时最多阻塞两秒 |

已经进入 Pending List 的消息，不会通过 > 再次读取。

### 13.3 ACK 消息确认

```redis
XACK stream.orders g1 1001-0
```

业务成功后执行 ACK，Redis 会将对应消息从消费者组和消费者自己的 PEL 中移除。

ACK 并不会删除 Stream 中的原始消息。

因此：

```redis
XRANGE stream.orders - +
```

仍然能够查询到已经 ACK 的消息。

---

## 14. Redis Stream 双循环消费机制

当前项目的后台消费者使用两个 while 循环。

完整业务流程图应与本笔记一起归档。

### 14.1 正常消费循环

```java
private void consumeSeckillOrders() {

    // 启动时优先恢复历史遗留消息
    handlePendingList();

    while (consumerRunning
            && !Thread.currentThread().isInterrupted()) {

        try {
            // 1. 使用 > 读取新消息
            // 2. 转换为 VoucherOrder
            // 3. 执行 MySQL 下单事务
            // 4. 事务成功后 ACK

        } catch (Exception e) {

            // 发生异常，优先恢复历史消息
            handlePendingList();
        }
    }
}
```

Spring Data Redis 读取新消息的核心代码：

```java
List<MapRecord<String, Object, Object>> orderMessages =
        stringRedisTemplate.opsForStream().read(
                Consumer.from("g1", "c1"),
                StreamReadOptions.empty()
                        .count(1)
                        .block(Duration.ofSeconds(2)),
                StreamOffset.create(
                        "stream.orders",
                        ReadOffset.lastConsumed()
                )
        );
```

在消费者组读取场景中，ReadOffset.lastConsumed() 对应 >。

### 14.2 Pending List 恢复循环

```java
private void handlePendingList() {

    while (consumerRunning
            && !Thread.currentThread().isInterrupted()) {

        try {
            // 1. 使用 0 读取自己的 Pending List
            // 2. 如果没有消息，return
            // 3. 重新执行数据库下单
            // 4. 成功后 ACK

        } catch (Exception e) {

            // 记录异常
            // 等待一秒后继续重试
        }
    }
}
```

读取 Pending List 时使用：

```java
StreamOffset.create(
        "stream.orders",
        ReadOffset.from("0")
)
```

整体执行顺序：

```text
应用启动
    ↓
检查并恢复自己的 Pending List
    ↓
Pending List 为空
    ↓
进入正常消费循环（>）
    ↓
读取新消息
    ↓
执行下单事务
    ↓
ACK
    ↓
继续读取新消息

如果发生异常：
    ↓
进入 Pending List 恢复循环（0）
    ↓
重新执行业务
    ↓
成功后 ACK
    ↓
Pending List 为空
    ↓
恢复正常消费（>）
```

启动时先恢复 Pending List，是为了处理上一次服务异常退出时留下的未确认消息。

注意：清空 Pending List 并不是直接删除 Pending List，而是每处理成功一条消息，就 ACK 一条消息。

### 14.3 消费者宕机后的任务恢复

Redis 不会主动判断消费者是否宕机，也不会自动将该消费者的 PEL 转移给其他消费者。

跨消费者恢复需要应用主动执行：

```redis
XCLAIM
XAUTOCLAIM
```

例如：

```redis
XAUTOCLAIM stream.orders g1 c2 60000 0-0 COUNT 10
```

表示让消费者 c2 尝试认领空闲时间超过 60 秒的待确认消息。

当前项目只实现 c1 自身的异常恢复，不实现跨消费者消息接管。

---

## 15. 后台 MySQL 下单与消费幂等性

### 15.1 后台下单的核心流程

```text
读取 Stream 消息
    ↓
封装 VoucherOrder
    ↓
获取 Redisson 用户锁
    ↓
通过 Spring 代理调用事务方法
    ↓
判断同一笔订单是否已经创建
    ↓
判断一人一单
    ↓
条件扣减 MySQL 库存
    ↓
保存订单
    ↓
事务提交
    ↓
释放 Redisson 锁
    ↓
XACK
```

虽然 HTTP 请求阶段已经通过 Lua 实现原子资格判断，但当前后台数据库下单方法仍然保留了 Redisson 用户锁，作为防御性的并发保护。

在当前严格单消费者、无其他并发下单入口的场景中，这把锁不是必需的。

### 15.2 为什么会出现重复消费？

假设以下情况发生：

```text
读取订单 1001
    ↓
MySQL 扣减库存
    ↓
创建订单
    ↓
事务提交成功
    ↓
ACK 失败
```

如果消息仍然留在 Pending List 中，消费者就可能再次读取订单 1001。

如果直接重新执行业务，就可能重复扣减库存。

### 15.3 消费幂等性实现

当前项目通过 orderId 判断该订单是否已经成功持久化：

```java
VoucherOrder existingOrder = getById(order.getId());

if (existingOrder != null) {

    if (order.getUserId().equals(existingOrder.getUserId())
            && order.getVoucherId().equals(
                    existingOrder.getVoucherId())) {

        // 同一笔订单已经成功创建
        // 不重复扣减库存
        return;
    }

    throw new IllegalStateException("订单信息不一致");
}
```

如果订单 ID、用户 ID 和优惠券 ID 完全一致，说明同一笔业务订单已经创建成功。

此时不再重复扣减库存，可以结束事务方法并进行消息确认。

如果是不同订单 ID 的重复购买，则属于业务冲突，不能直接当作消费成功。

### 15.4 一人一单与幂等性的区别

| 机制 | 解决的问题 |
|---|---|
| 一人一单 | 同一个用户创建两笔不同订单 |
| 消费幂等性 | 同一笔订单被重复处理 |
| 防止超卖 | 总购买数量超过库存 |
| MySQL 事务 | 库存扣减与订单创建不一致 |

Redis Stream 允许未确认消息被重新处理，因此不能假设每条消息只执行一次。

正确的设计思路是：

允许消息重复交付，通过消费幂等性避免业务结果重复。

---

## 16. Redis 与 MySQL 最终一致性

### 16.1 为什么 Redis 和 MySQL 都需要扣减库存？

Redis 保存当前可抢购库存。

MySQL 保存最终持久化的业务库存与订单。

假设初始库存为 100，有三个用户抢购成功：

| 阶段 | Redis 库存 | MySQL 库存 | 待处理订单 |
|---|---:|---:|---:|
| 初始状态 | 100 | 100 | 0 |
| 三个用户抢购成功 | 97 | 100 | 3 |
| 第一笔订单完成 | 97 | 99 | 2 |
| 第二笔订单完成 | 97 | 98 | 1 |
| 第三笔订单完成 | 97 | 97 | 0 |

这不是重复扣减同一份库存，而是两份数据在不同时间完成更新。

系统允许暂时不一致，在所有订单正确处理后实现最终一致。

### 16.2 用户查询库存应该读取哪里？

秒杀期间，当前可抢购库存应以 Redis 为准。

正式订单是否创建成功，应以 MySQL 持久化结果为准。

这是推荐的数据读取职责划分，并不代表当前项目所有优惠券查询接口都已经完成对应改造。

### 16.3 返回订单 ID 是否代表下单成功？

不一定。

当前返回 orderId 仅表示：

- 用户已获得抢购资格。
- Redis 库存已预扣。
- 订单消息已写入 Stream。

MySQL 订单可能尚未创建。

真实系统可以进一步设计订单状态：

```text
PENDING：等待创建
SUCCESS：创建成功
FAILED：创建失败
```

当前项目尚未实现完整的异步订单状态查询机制。

---

## 17. 失败补偿机制（尚未实现）

如果 MySQL 暂时连接失败，应保留 Redis 预扣库存，通过 Pending List 继续重试。

如果确认订单最终无法完成，则需要考虑失败补偿。

例如：

```redis
INCR seckill:stock:7
SREM seckill:order:7 1001
```

分别表示：

- 恢复该订单预扣的库存。
- 移除用户的购买资格。

但不能在一次数据库操作失败后立即执行补偿。

必须首先确认订单未成功提交，并确保该订单不会在补偿完成之后再次执行。

补偿操作本身也需要考虑原子性、幂等性以及消息状态。

当前项目只有持续重试机制，没有实现正式的失败补偿流程。

---

## 18. 当前项目代码阅读索引

### seckill.lua

主要职责：

- 判断库存。
- 判断一人一单。
- 预扣 Redis 库存。
- 记录购买资格。
- XADD 生产订单消息。

### VoucherOrderServiceImpl

| 方法 | 主要职责 |
|---|---|
| seckillVoucher() | HTTP 请求入口、资格判断、返回订单 ID |
| startConsumer() | 启动后台消费线程 |
| consumeSeckillOrders() | 正常消费新消息 |
| handlePendingList() | 恢复未确认消息 |
| processOrderMessage() | 解析订单消息、执行业务、ACK |
| handleVoucherOrder() | 获取用户锁、通过代理调用事务 |
| createVoucherOrder() | 幂等判断、MySQL 库存扣减与订单保存 |
| stopConsumer() | 应用关闭时停止后台线程 |

### RedisWorker

负责生成全局业务订单 ID。

### RedissonClient 配置

负责建立 Redisson 与 Redis 的连接，并提供分布式锁接口。

---

## 19. Redis CLI 调试命令

### 查看秒杀库存

```redis
GET seckill:stock:7
```

### 查看已获得购买资格的用户

```redis
SMEMBERS seckill:order:7
```

### 查看 Stream 中的全部消息

```redis
XRANGE stream.orders - +
```

### 查看 Stream 消息数量

```redis
XLEN stream.orders
```

### 查看消费者组

```redis
XINFO GROUPS stream.orders
```

### 查看消费者

```redis
XINFO CONSUMERS stream.orders g1
```

### 查看待确认消息数量

```redis
XPENDING stream.orders g1
```

### 查看待确认消息详细信息

```redis
XPENDING stream.orders g1 - + 10
```

### 查看指定消费者的 Pending List

```redis
XPENDING stream.orders g1 - + 10 c1
```

正常情况下，所有订单处理完成之后：

- Redis 库存与 MySQL 库存达到一致。
- MySQL 中存在对应订单。
- Pending List 数量为 0。
- Stream 中仍然保留原始消息。

不要为了清空 Pending List 而直接删除 Stream 或消费者组。

---

## 20. 当前实现的局限性与未来扩展

当前版本属于教学型异步秒杀系统，已经实现核心业务流程，但不是完整的生产级可靠消息系统。

| 问题 | 当前状态 |
|---|---|
| Redis 原子资格判断 | 已实现 |
| MySQL 条件扣减 | 已实现 |
| 数据库事务 | 已实现 |
| Redis Stream 异步消费 | 已实现 |
| 启动时恢复自己的 PEL | 已实现 |
| 消费异常恢复 | 已实现 |
| 基于订单 ID 的消费幂等判断 | 已实现 |
| 跨消费者消息接管 | 未实现 |
| 最大重试次数 | 未实现 |
| 死信队列 | 未实现 |
| 自动库存补偿 | 未实现 |
| 异步订单状态查询 | 未实现 |
| Stream 历史消息清理策略 | 未实现 |
| 多实例消费者命名管理 | 未实现 |
| Redis 持久化与故障切换保障 | 尚未专项验证 |

尤其需要注意：

当前 Pending List 恢复采用持续重试。如果某条消息永久无法处理，消费者可能一直卡在恢复循环中，无法继续处理新订单。

后续可在独立工程项目中结合真实业务需求，继续学习 RabbitMQ、可靠消息传递、死信处理、幂等性、订单状态机与失败补偿。

---

## 21. 面试复习重点

1. 为什么直接查询库存再扣减会发生超卖？
2. MySQL 条件更新如何保证库存安全？
3. 为什么一人一单需要并发控制？
4. synchronized 为什么不适合分布式服务？
5. SET NX EX 为什么必须原子执行？
6. 为什么释放 Redis 锁需要 Lua？
7. Redisson 如何实现可重入锁？
8. Redisson 为什么需要 Pub/Sub 和限时重试？
9. WatchDog 如何解决锁提前过期问题？
10. Redis 主从切换为什么可能造成锁丢失？
11. 为什么事务必须在释放锁之前提交？
12. 为什么异步线程不能直接使用 UserHolder？
13. Redis Lua 为什么可以替代资格判断阶段的分布式锁？
14. BlockingQueue 有哪些可靠性问题？
15. Redis Stream 为什么需要消费者组？
16. > 和 0 分别代表什么？
17. Pending List 为什么分为消费者组和消费者两个层级？
18. 为什么必须在 MySQL 事务成功后 ACK？
19. MySQL 提交成功但是 ACK 失败怎么办？
20. Redis 和 MySQL 如何实现最终一致性？
21. 消费幂等性与一人一单有什么区别？
22. 如果订单最终无法创建，如何进行库存补偿？

---

## 22. 阶段学习总结

本阶段通过优惠券秒杀业务，完成了从基础 CRUD 向高并发、分布式和异步业务处理的学习过渡。

最大的收获不是掌握某一个 Redis API，而是理解技术方案如何随着业务问题不断演进：

- 并发控制负责业务正确性。
- Redis 负责快速资格判断。
- 异步处理负责缩短响应时间。
- 消息队列负责生产者与消费者之间的数据传递。
- ACK 与 Pending List 负责未确认消息恢复。
- 消费幂等性负责避免重复执行业务。
- MySQL 事务负责数据库内部一致性。
- 重试与补偿机制负责进一步保障最终一致性。

技术之间相互配合，但不能相互替代。

当前 Redis 秒杀与消息队列模块知识验收通过。

本笔记依据实际学习过程和当前业务源码整理，知识验收不等同于生产环境可靠性验证或完整的工程测试验收。