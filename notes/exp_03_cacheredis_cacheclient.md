# Redis 缓存问题与 CacheClient 封装

## 一、三种常见缓存问题及代码实现

### 1. 缓存穿透（Cache Penetration）

**问题：** 用户持续请求数据库中不存在的数据，Redis 缓存也没有对应 Key，导致请求不断穿透缓存访问数据库。

**解决方案：缓存空对象（Null Value）**

```java
// 数据库查询
R r = dbFallback.apply(id);

if (r == null) {
    // 缓存空对象，设置较短 TTL
    stringRedisTemplate.opsForValue().set(
        key, "", CACHE_NULL_TTL, TimeUnit.MINUTES
    );
    return null;
}

// 数据存在，正常写入缓存
this.set(key, r, time, unit);
return r;
```

**读取时的关键判断：**

```java
if (StrUtil.isNotEmpty(json)) {
    return JSONUtil.toBean(json, type);
}

// json != null 说明 Redis 中存在 Key，
// 只是 Value 为空字符串，即之前缓存了空对象
if (json != null) {
    return null;
}
```

注意区分：
- `json == null`：Redis 中不存在这个 Key。
- `json.equals("")`：Key 存在，但是缓存的是空对象。
- `StrUtil.isNotEmpty(json)`：存在有效缓存数据。

### 2. 缓存击穿（Cache Breakdown）

**问题：** 某个热点 Key 突然失效，大量并发请求同时访问数据库，造成数据库压力骤增。

有两种主要解决方案。

#### 方案 A：互斥锁（Mutex）

多个线程同时发现缓存失效时，只允许一个线程获取锁并查询数据库重建缓存，其他线程等待并重试。

```java
boolean isLock = tryLock(lockKey);

if (!isLock) {
    Thread.sleep(50);
    return queryWithMutex(id);
}

try {
    // 获取锁成功，查询数据库
    Shop shop = getById(id);

    // 重建缓存
    stringRedisTemplate.opsForValue().set(
        key, JSONUtil.toJsonStr(shop),
        CACHE_SHOP_TTL, TimeUnit.MINUTES
    );

    return shop;
} finally {
    // 无论正常结束还是异常，都释放锁
    unLock(lockKey);
}
```

获取锁：

```java
private boolean tryLock(String key) {
    return Boolean.TRUE.equals(
        stringRedisTemplate.opsForValue()
            .setIfAbsent(key, "1", 10, TimeUnit.SECONDS)
    );
}
```

课程初始版本使用 `SETNX + TTL` 实现分布式锁。

注意：生产实现还需要唯一锁标识，以及 Lua 原子校验并删除，避免锁过期后误删其他线程的锁。

#### 方案 B：逻辑过期（Logical Expiration）

**核心特点：缓存不设置 Redis TTL，而是在 Value 内部保存逻辑过期时间。**

Redis 中存储：

```json
{
  "expireTime": "2026-12-01T10:00:00",
  "data": {
    "id": 1,
    "name": "shop"
  }
}
```

核心代码：

```java
RedisData redisData = JSONUtil.toBean(json, RedisData.class);

R r = JSONUtil.toBean(
    (JSONObject) redisData.getData(), type
);

LocalDateTime expireTime = redisData.getExpireTime();

// 未过期，直接返回
if (expireTime.isAfter(LocalDateTime.now())) {
    return r;
}

// 已过期，尝试获取锁
boolean isLock = tryLock(lockKey);

if (isLock) {
    CACHE_REBUILD_EXECUTOR.submit(() -> {
        try {
            R data = dbFallback.apply(id);

            if (data != null) {
                // 重建缓存
                this.setWithLogicalExpire(key, data, time, unit);
            }
        } finally {
            unLock(lockKey);
        }
    });
}

// 不论是否拿到锁，都先返回旧数据
return r;
```

与互斥锁方案的区别：

| 对比 | 互斥锁 | 逻辑过期 |
|---|---|---|
| 缓存过期后 | 等待重建 | 返回旧数据 |
| 是否阻塞请求 | 可能阻塞 | 不阻塞 |
| 是否异步重建 | 不一定 | 是 |
| 数据一致性 | 相对更新鲜 | 允许短暂旧数据 |
| 适用场景 | 对数据新鲜度要求较高 | 对可用性要求较高的热点数据 |

逻辑过期的前提是：缓存必须提前预热。缓存真正不存在时，不能直接依靠逻辑过期方案完成首次查询。

### 3. 缓存雪崩（Cache Avalanche）

**问题：** 大量缓存 Key 在同一时间失效，或者 Redis 整体不可用，导致大量请求涌向数据库。

常见解决方案：

- TTL 添加随机值，避免大量 Key 同时过期。
- Redis 高可用部署，降低整体不可用风险。
- 服务降级、限流，保护数据库。
- 合理设置缓存预热策略。

注意：当前 CacheClient 并没有单独封装缓存雪崩处理方法。

---

## 二、CacheClient 通用缓存工具类

### 1. 为什么需要封装？

以前在 ShopServiceImpl 中，缓存查询、JSON 序列化、过期判断、缓存重建等逻辑都写在业务代码中。

如果 UserService、CouponService 也需要缓存，就会产生大量重复代码。

因此将通用缓存逻辑抽取到：

```java
@Component
@Slf4j
public class CacheClient {
    private final StringRedisTemplate stringRedisTemplate;

    public CacheClient(StringRedisTemplate stringRedisTemplate) {
        this.stringRedisTemplate = stringRedisTemplate;
    }
}
```

使用 Spring 注入 StringRedisTemplate，统一管理 Redis 缓存操作。

### 2. 四个核心方法

| 方法 | 功能 |
|---|---|
| set | 普通缓存写入，支持 TTL |
| setWithLogicalExpire | 写入带逻辑过期时间的缓存 |
| queryWithPassThrough | 查询缓存，使用空对象解决缓存穿透 |
| queryWithLogicalExpire | 查询缓存，使用逻辑过期解决缓存击穿 |

#### 方法一：普通缓存写入

```java
public void set(
    String key, Object value, Long time, TimeUnit unit
) {
    stringRedisTemplate.opsForValue().set(
        key, JSONUtil.toJsonStr(value), time, unit
    );
}
```

任意 Java 对象序列化为 JSON，存入 Redis，并设置 TTL。

#### 方法二：逻辑过期缓存写入

```java
public void setWithLogicalExpire(
    String key, Object value, Long time, TimeUnit unit
) {
    RedisData redisData = new RedisData();

    redisData.setData(value);

    redisData.setExpireTime(
        LocalDateTime.now().plusSeconds(unit.toSeconds(time))
    );

    stringRedisTemplate.opsForValue().set(
        key, JSONUtil.toJsonStr(redisData)
    );
}
```

通过 RedisData 包装业务对象和逻辑过期时间。

这里没有设置 Redis TTL，因此 Redis 不会自动删除这个 Key。

#### 方法三：缓存穿透查询

```java
public <R, ID> R queryWithPassThrough(
    String keyPrefix,
    ID id,
    Class<R> type,
    Function<ID, R> dbFallback,
    Long time,
    TimeUnit unit
)
```

几个关键参数：

- `keyPrefix`：Redis Key 前缀。
- `id`：业务数据 ID。
- `type`：反序列化目标类型。
- `dbFallback`：数据库查询方法，由调用者传入。
- `time / unit`：缓存过期时间。

核心代码：

```java
R r = dbFallback.apply(id);

if (r == null) {
    // 缓存空对象
    stringRedisTemplate.opsForValue().set(
        key, "", CACHE_NULL_TTL, TimeUnit.MINUTES
    );
    return null;
}

this.set(key, r, time, unit);
return r;
```

#### 方法四：逻辑过期查询

```java
public <R, ID> R queryWithLogicalExpire(
    String keyPrefix,
    ID id,
    Class<R> type,
    Function<ID, R> dbFallback,
    Long time,
    TimeUnit unit
)
```

主要流程：

1. 查询 Redis。
2. 判断缓存是否存在。
3. 将 JSON 转换为 RedisData。
4. 获取内部 data 并转换为指定类型。
5. 判断逻辑过期时间。
6. 未过期直接返回。
7. 已过期尝试获取锁。
8. 获取锁成功，提交线程池异步重建缓存。
9. 返回旧数据。

线程池：

```java
private static final ExecutorService CACHE_REBUILD_EXECUTOR =
    Executors.newFixedThreadPool(10);
```

作用：将缓存重建任务交给后台线程执行，避免当前 HTTP 请求等待数据库查询和缓存写入。

---

## 三、Java 泛型与函数式接口

这是 CacheClient 封装中值得理解的 Java 语法。

### 1. 为什么使用泛型？

```java
<R, ID>
```

- `R`：返回的数据类型，例如 Shop、User、Coupon。
- `ID`：业务 ID 类型，例如 Long、String。

这样一个 CacheClient 就可以服务不同业务，而不需要为每种实体编写一套缓存工具类。

### 2. 为什么需要 Class<R>？

```java
Class<R> type
```

JSON 反序列化时，需要知道最终转换成什么 Java 类型。

例如：

```java
JSONUtil.toBean(json, Shop.class);
```

通用封装后，就把 Shop.class 作为参数传进来。

### 3. 为什么使用 Function<ID, R>？

```java
Function<ID, R> dbFallback
```

CacheClient 不应该依赖具体的 ShopMapper 或 UserMapper。

因此让业务层把数据库查询方法传进来。

例如：

```java
Shop shop = cacheClient.queryWithPassThrough(
    CACHE_SHOP_KEY,
    id,
    Shop.class,
    this::getById,
    CACHE_SHOP_TTL,
    TimeUnit.MINUTES
);
```

这里：

```java
this::getById
```

是方法引用，本质上是把当前 Service 的 `getById` 方法传递给 CacheClient。

CacheClient 内部通过：

```java
dbFallback.apply(id);
```

调用它。

这样 CacheClient 不需要知道数据库具体怎么查询，只负责缓存流程。

---

## 四、代码审查与工程注意事项

当前课程代码适合理解缓存设计，但不能直接认为已经具备生产环境的完整安全性。

### 1. 分布式锁安全性

当前：

```java
setIfAbsent(key, "1", 10, TimeUnit.SECONDS);
```

生产实现应使用唯一锁标识，并通过 Lua 原子校验锁值后删除，防止误删其他线程的锁。

### 2. 逻辑过期锁 Key

当前 CacheClient：

```java
String lockKey = LOCK_SHOP_KEY + id;
```

这里写死了商铺锁前缀，与通用 CacheClient 的设计不完全一致。

如果以后用于 User 或 Coupon，应考虑传入通用锁前缀，避免不同业务发生 Key 冲突。

### 3. 线程池异常处理

当前使用：

```java
Executors.newFixedThreadPool(10);
```

适合课程演示。实际工程中还需要考虑队列容量、拒绝策略、线程命名和关闭等生命周期管理问题。

另外，如果提交任务时发生拒绝执行，任务内部的 finally 不会执行，需要保证锁能够得到妥善释放。

### 4. 缓存重建异常

如果数据库查询失败，不能直接把异常吞掉后认为缓存已经重建成功。

需要记录异常、保证锁释放，并考虑旧缓存持续过期后的处理策略。

### 5. 逻辑过期的适用边界

逻辑过期允许短时间返回旧数据，因此不适合所有业务。

例如，库存、账户余额等需要严格正确性的业务，不能简单使用返回旧数据的方案。

---

## 五、总结

本节核心成果：

1. 理解缓存穿透、击穿、雪崩及其对应解决方案。
2. 实现普通缓存、缓存空值、互斥锁和逻辑过期。
3. 将重复缓存逻辑抽取为 CacheClient。
4. 利用泛型、Class<R> 和 Function<ID, R> 实现通用缓存查询。
5. 理解业务 Service 与缓存工具类之间的职责分离。

**核心设计思想：业务层负责提供数据查询方法，CacheClient 负责统一处理缓存策略。**