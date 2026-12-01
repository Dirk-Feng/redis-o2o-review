# 秒杀库存扣减与超卖问题

## 1. 什么是超卖？

假设优惠券库存为 1，两个用户同时发起秒杀请求：

- 用户 A 查询库存，发现还有 1 张。
- 用户 B 查询库存，也发现还有 1 张。
- 两个请求都尝试创建订单。

如果只是先查询库存，再在 Java 中执行 `stock - 1`，可能导致两个请求都认为自己可以购买，最终出现超卖。

核心问题：**查询库存和扣减库存不是一个原子操作。**

## 2. 乐观锁的演进

### 2.1 版本号乐观锁

通过版本号判断数据是否发生变化：

```sql
UPDATE tb_seckill_voucher
SET stock = stock - 1,
    version = version + 1
WHERE voucher_id = ?
AND version = ?;
```

只有数据库中的版本号仍然等于之前读取的版本号，才允许更新。

缺点：并发请求读取到相同版本号时，只有一个请求能够更新成功，其他请求需要重新尝试。

### 2.2 CAS：比较库存后更新

进一步简化，不再使用单独的版本号，而是直接比较库存：

```sql
UPDATE tb_seckill_voucher
SET stock = stock - 1
WHERE voucher_id = ?
AND stock = ?;
```

这里的 `stock = ?` 使用之前查询得到的库存值。

例如两个请求都读取到库存 10：

- A 更新成功，库存变为 9。
- B 再执行时，发现库存不等于 10，更新失败。

这就是 CAS（Compare And Set）的基本思想。

### 2.3 优化：只判断库存大于 0

实际库存扣减业务不一定需要保证库存与之前读取的值完全一致，只需要保证库存不会小于 0。

因此可以进一步简化：

```sql
UPDATE tb_seckill_voucher
SET stock = stock - 1
WHERE voucher_id = ?
AND stock > 0;
```

优势：

- 不需要比较之前读取的库存。
- 只要还有库存，就允许继续扣减。
- 避免因为库存发生正常变化而产生不必要的更新失败。
- 利用数据库条件更新保证库存不会被扣成负数。

注意：这种方案属于条件更新，并不是严格意义上的传统 CAS 乐观锁。

## 3. 为什么 UPDATE 能解决超卖？

MySQL InnoDB 执行 UPDATE 时会对相关记录加锁。

假设库存为 1，A、B 两个请求同时执行：

1. A 获得相关行锁，检查 `stock > 0`，条件成立。
2. A 执行库存扣减，库存变为 0。
3. B 等待 A 释放行锁。
4. A 提交事务，释放行锁。
5. B 获得锁，重新检查更新条件，发现库存已经为 0。
6. B 更新失败，影响行数为 0。

因此只有一个请求能够扣减成功。

**核心：条件 UPDATE + InnoDB 行锁。**

这里不需要自己额外编写 Java 锁或 Redis 分布式锁来解决库存超卖。

## 4. 事务的作用

当前秒杀业务还需要保证库存扣减和订单创建的一致性。

```java
@Transactional
public Result seckillVoucher(Long voucherId) {
    // 1. 条件扣减库存

    // 2. 生成全局订单 ID

    // 3. 创建订单

    // 4. 返回结果
}
```

事务负责保证：

- 库存扣减成功，订单创建成功：提交事务。
- 库存扣减成功，但订单创建失败并抛出异常：回滚库存扣减。

注意：

Redis 的 INCR 操作不受 MySQL 事务管理。即使数据库事务回滚，已经生成的订单 ID 也不会回退。ID 不连续是允许的。

## 5. 各机制的职责总结

| 机制 | 作用 |
|---|---|
| 条件 UPDATE | 保证只有库存大于 0 时才允许扣减 |
| InnoDB 行锁 | 协调多个请求对同一行数据的并发修改 |
| UPDATE 原子性 | 保证单次库存更新不会执行到一半 |
| @Transactional | 保证库存扣减和订单创建作为一个事务提交或回滚 |
| RedisWorker | 生成全局唯一订单 ID |

## 6. 最终理解

当前秒杀库存扣减方案的完整思路：

**通过数据库条件 UPDATE 实现原子库存扣减，利用 InnoDB 行锁协调并发请求，再通过 Spring 事务保证库存扣减和订单创建的一致性。**

这是常见的数据库层面防超卖方案。



## 7. 一人一单：用户级锁与 Spring 事务代理

### 7.1 业务需求与并发问题

业务要求：同一个用户对同一张优惠券只能成功购买一次。

最初的实现是在创建订单之前查询数据库：

```java
Long userId = UserHolder.getUser().getId();

int count = query()
        .eq("user_id", userId)
        .eq("voucher_id", voucherId)
        .count();

if (count > 0) {
    return Result.fail("用户已经购买");
}
```

但是这种方式存在并发问题：

1. 请求 A 查询数据库，发现用户没有购买记录。
2. 请求 B 几乎同时查询数据库，也发现没有购买记录。
3. 两个请求都通过判断，分别创建订单。
4. 最终同一个用户购买了两次。

**问题根源：查询购买记录与创建订单之间存在并发竞争。**

### 7.2 使用 synchronized 实现用户级锁

解决思路：根据用户 ID 加锁，让同一个用户的多个请求串行执行。

```java
Long userId = UserHolder.getUser().getId();

synchronized (userId.toString().intern()) {
    // 创建订单
}
```

这里使用用户 ID 作为锁对象：

- 同一个用户：使用相同的锁，多个请求依次执行。
- 不同用户：使用不同的锁，可以并发执行。

这样避免了对整个秒杀业务加一把全局锁，提高了并发处理能力。

注意：synchronized 只能协调同一个 JVM 内的线程，无法直接解决多服务器部署下的并发问题。

### 7.3 为什么需要 Spring AOP 代理？

创建订单的方法需要数据库事务：

```java
@Transactional
public Result createVoucherOrder(Long voucherId) {
    // 查询是否已经购买

    // 扣减库存

    // 创建订单
}
```

Spring 通过 AOP 代理实现事务增强。

可以将其理解为：

- 原始对象 Target：执行真正的业务代码。
- 代理对象 Proxy：负责事务拦截、开启事务、提交或回滚。
- 代理对象内部调用原始对象的方法。

但是，如果在同一个类中直接调用：

```java
this.createVoucherOrder(voucherId);
```

就会绕过 Spring 代理，直接调用原始对象的方法，导致事务增强不生效。

因此需要获取当前代理对象：

```java
IVoucherOrderService proxy =
        (IVoucherOrderService) AopContext.currentProxy();

return proxy.createVoucherOrder(voucherId);
```

这里的 `IVoucherOrderService` 是接口类型，Spring 代理对象可以实现该接口，因此能够使用接口引用接收代理对象。

注意：JDK 动态代理通过实现接口创建代理；CGLIB 则通过继承目标类创建代理。两者的具体类型不同，但都可以实现代理增强。

使用 `AopContext.currentProxy()` 需要开启代理暴露，例如：

```java
@EnableAspectJAutoProxy(exposeProxy = true)
```

### 7.4 为什么事务和锁的顺序非常重要？

正确的实现结构：

```java
@Override
public Result seckillVoucher(Long voucherId) {

    Long userId = UserHolder.getUser().getId();

    synchronized (userId.toString().intern()) {

        IVoucherOrderService proxy =
                (IVoucherOrderService) AopContext.currentProxy();

        return proxy.createVoucherOrder(voucherId);
    }
}

@Transactional
public Result createVoucherOrder(Long voucherId) {

    // 1. 查询用户是否已经购买

    // 2. 条件扣减库存

    // 3. 创建订单

    return Result.ok();
}
```

完整执行流程：

1. 进入 `seckillVoucher()`。
2. 获取当前用户 ID，并获取用户级锁。
3. 通过 `AopContext.currentProxy()` 获取 Spring 代理对象。
4. 调用代理对象的 `createVoucherOrder()`。
5. Spring 事务拦截器开启数据库事务。
6. 执行购买记录检查、库存扣减和订单创建。
7. 数据库事务提交或回滚。
8. 代理方法返回。
9. 退出 synchronized 代码块，释放用户锁。

**核心：用户锁必须覆盖完整的数据库事务生命周期，而不只是覆盖业务方法的执行过程。**

### 7.5 为什么不能给两个方法都添加 @Transactional？

Spring 默认事务传播行为是 `Propagation.REQUIRED`：

- 当前没有事务：创建新事务。
- 当前已有事务：加入已有事务。

如果外层 `seckillVoucher()` 也添加 `@Transactional`，那么内层 `createVoucherOrder()` 默认会加入外层事务。

这样可能出现：

1. 外层事务开启。
2. 获取用户锁。
3. 内层方法加入外层事务。
4. 内层方法返回，但事务尚未提交。
5. synchronized 释放用户锁。
6. 外层事务才提交。

此时另一个相同用户的请求可能已经获得锁，但数据库还没有提交上一笔订单，导致重复购买。

因此当前设计中：

- `seckillVoucher()`：不添加事务，负责加锁和调用。
- `createVoucherOrder()`：添加事务，负责数据库业务操作。

### 7.6 各技术机制的职责

| 技术 | 主要职责 |
|---|---|
| synchronized | 控制同一用户在当前 JVM 内的并发请求 |
| Spring AOP 代理 | 确保内部调用经过事务增强 |
| @Transactional | 保证库存扣减与订单创建的事务一致性 |
| 数据库购买记录查询 | 判断用户是否已经购买 |
| 数据库唯一索引 | 在数据库层兜底防止重复订单 |

生产环境中还需要考虑：

- 多实例部署时，synchronized 无法协调不同 JVM。
- 可以进一步使用 Redis 分布式锁实现跨实例协调。
- 建议在数据库增加 `(user_id, voucher_id)` 联合唯一索引，作为最终的数据一致性保障。

### 7.7 最终总结

一人一单是业务目标，各种技术机制共同完成这个目标：

- 用户级锁：解决同一用户的并发访问问题。
- Spring AOP 代理：保证事务增强能够正确执行。
- 数据库事务：保证库存扣减与订单创建的一致性。
- 数据库唯一索引：提供最终的数据完整性保障。

**核心思想：通过用户级锁串行化同一用户的请求，并确保前一个请求的数据库事务完成后，才允许下一个请求进行购买记录检查。**