# 探店笔记点赞功能与工程架构扩展

> TASK07-EXT · 黑马点评 Redis 实战学习笔记  
> 学习日期：2026-12-08  
> 当前实现：Redis ZSet 点赞及点赞用户排行榜  
> 扩展学习：MySQL 点赞关系、Transactional Outbox、消息乱序与最终一致性

# Part I：课程业务实现

## 1. 原始点赞功能

最初的点赞功能非常简单，仅通过 MySQL 更新笔记的点赞数量。

```java
blogService.update()
        .setSql("liked = liked + 1")
        .eq("id", id)
        .update();
```

数据库中的 Blog 表保存 liked 字段，记录笔记的点赞总数。

但是这种方式存在以下问题：

- 同一个用户可以无限重复点赞。
- 无法判断当前用户是否已经点赞。
- 无法取消点赞。
- 无法查询具体有哪些用户点赞。
- 无法按照点赞时间展示点赞用户。

根本原因是数据库只记录了点赞数量，没有记录用户与笔记之间的点赞关系。

## 2. 需求分析

完善后的点赞功能需要满足：

1. 同一个用户只能对同一篇笔记点赞一次。
2. 再次点击点赞按钮时取消点赞。
3. 查询笔记时返回当前用户的点赞状态。
4. 笔记详情页展示最早点赞的五位用户。

前三个需求可以通过 Redis Set 实现。

第四个需求涉及点赞时间排序，因此进一步引入 Redis ZSet。

## 3. 第一版：Redis Set

### 3.1 数据结构设计

每篇笔记对应一个 Redis Set。

```text
Key: blog:liked:4
Type: Set
Value: [1001, 1002, 1003]
```

其中：

- 4 为 Blog ID。
- 1001、1002、1003 为已经点赞的用户 ID。

Redis 保存具体点赞关系，MySQL 保存点赞总数。

Set 具有成员去重和快速成员查询的能力，因此适合判断当前用户是否已经点赞。

### 3.2 核心 Redis 命令

| 命令 | Java API | 作用 |
|---|---|---|
| SISMEMBER | opsForSet().isMember() | 判断用户是否点赞 |
| SADD | opsForSet().add() | 添加点赞关系 |
| SREM | opsForSet().remove() | 移除点赞关系 |
| SCARD | opsForSet().size() | 获取点赞成员数量 |
| SMEMBERS | opsForSet().members() | 查询所有点赞用户 |

### 3.3 点赞业务流程

```text
用户点击点赞按钮
    ↓
获取当前登录用户 ID
    ↓
SISMEMBER 判断是否已经点赞
    ↓
是否已经点赞？
    ├── 否
    │    ↓
    │   MySQL liked + 1
    │    ↓
    │   更新成功后执行 SADD
    │    ↓
    │   点赞成功
    │
    └── 是
         ↓
        MySQL liked - 1
         ↓
        更新成功后执行 SREM
         ↓
        取消点赞成功
```

核心代码示意：

```java
String blogLikedKey = "blog:liked:" + blogId;

Boolean hasLiked = stringRedisTemplate.opsForSet()
        .isMember(blogLikedKey, userId.toString());

if (Boolean.FALSE.equals(hasLiked)) {

    // 未点赞，增加点赞数量
    boolean likeCountUpdated = update()
            .setSql("liked = liked + 1")
            .eq("id", blogId)
            .update();

    if (likeCountUpdated) {
        stringRedisTemplate.opsForSet()
                .add(blogLikedKey, userId.toString());
    }

} else if (Boolean.TRUE.equals(hasLiked)) {

    // 已点赞，减少点赞数量
    boolean likeCountUpdated = update()
            .setSql("liked = liked - 1")
            .eq("id", blogId)
            .gt("liked", 0)
            .update();

    if (likeCountUpdated) {
        stringRedisTemplate.opsForSet()
                .remove(blogLikedKey, userId.toString());
    }
}
```

以上为核心逻辑示意，省略了登录校验、异常处理及返回结果。

需要注意，数据库条件 `liked > 0` 只能防止点赞数量变成负数，不能解决整个点赞业务的并发问题。

## 4. 查询当前用户是否点赞

为了让前端正确显示点赞按钮，需要在 Blog 实体中增加 isLike 属性。

```java
// 当前登录用户是否点赞，不对应数据库字段
@TableField(exist = false)
private Boolean isLike;
```

该属性与当前登录用户有关，而不是 Blog 本身的固定属性。

例如：

```text
Blog 4

用户 1001 查询：isLike = true
用户 1002 查询：isLike = false
```

因此 isLike 不应该直接保存到 Blog 数据库表中，而应该在每次查询时动态填充。

需要修改的业务包括：

- queryBlogById：查询笔记详情。
- queryHotBlog：分页查询热门笔记。

可以提取一个公共方法：

```java
private void fillBlogLikeStatus(Blog blog) {

    // 未登录用户默认未点赞
    if (UserHolder.getUser() == null) {
        blog.setIsLike(false);
        return;
    }

    // 查询当前用户的点赞状态
    Long userId = UserHolder.getUser().getId();
    String blogLikedKey = "blog:liked:" + blog.getId();

    Boolean hasLiked = stringRedisTemplate.opsForSet()
            .isMember(blogLikedKey, userId.toString());

    blog.setIsLike(Boolean.TRUE.equals(hasLiked));
}
```

同时保持原有笔记作者信息、分页和排序逻辑不变。

## 5. 第二版：Redis ZSet

### 5.1 为什么需要从 Set 升级到 ZSet？

Set 可以判断有哪些用户点赞，但是不能按照点赞时间排序。

当前前端笔记详情页需要展示最早点赞的五位用户，并发出以下请求：

```http
GET /api/blog/likes/4
```

因此需要记录每个用户的点赞时间，并支持有序查询。

ZSet（Sorted Set）同时具备：

- Member 唯一性。
- 成员查询能力。
- 基于 Score 的排序能力。

### 5.2 数据结构设计

```text
Key: blog:liked:4
Type: ZSet
```

| Member（userId） | Score（点赞时间） |
|---|---:|
| 1003 | 1796706000000 |
| 1001 | 1796706060000 |
| 1002 | 1796706120000 |

Score 使用毫秒时间戳：

```java
System.currentTimeMillis()
```

上表时间戳仅为示例。

由于 Score 越小代表点赞时间越早，因此可以通过升序排名获取最早点赞的用户。

### 5.3 Set 与 ZSet 的 API 对照

| 业务 | Set | ZSet |
|---|---|---|
| 判断是否点赞 | SISMEMBER | ZSCORE |
| 添加点赞 | SADD | ZADD |
| 取消点赞 | SREM | ZREM |
| 获取成员数量 | SCARD | ZCARD |
| 查询前五位成员 | 不支持按时间排序 | ZRANGE 0 4 |
| 查询最近五位成员 | 不支持按时间排序 | ZREVRANGE 0 4 |

判断用户是否已经点赞：

```java
Double likeScore = stringRedisTemplate.opsForZSet()
        .score(blogLikedKey, userId.toString());

boolean hasLiked = likeScore != null;
```

添加点赞：

```java
stringRedisTemplate.opsForZSet().add(
        blogLikedKey,
        userId.toString(),
        System.currentTimeMillis()
);
```

取消点赞：

```java
stringRedisTemplate.opsForZSet()
        .remove(blogLikedKey, userId.toString());
```

MySQL 点赞数量的更新流程保持不变。

需要注意，如果历史 Key 仍然是 Set 类型，不能直接对其执行 ZSet 命令，否则会发生 WRONGTYPE 异常。

旧 Set 数据迁移到 ZSet 时可以保留用户 ID，但无法恢复原本没有记录的点赞时间。

## 6. 点赞用户排行榜

### 6.1 接口设计

| 项目 | 内容 |
|---|---|
| 请求方式 | GET |
| 后端路径 | /blog/likes/{id} |
| 请求参数 | Blog ID |
| 返回值 | UserDTO 列表 |
| 查询范围 | 最早点赞的五位用户 |

业务流程：

```text
查询点赞用户排行榜
    ↓
ZRANGE 查询前五位用户 ID
    ↓
将字符串 ID 转换为 Long
    ↓
批量查询 MySQL 用户信息
    ↓
保持 Redis 原始排序
    ↓
转换为 UserDTO
    ↓
返回前端
```

Redis 查询代码：

```java
Set<String> likedUserIds = stringRedisTemplate.opsForZSet()
        .range(blogLikedKey, 0, 4);
```

range() 根据 Score 从小到大查询。

reverseRange() 根据 Score 从大到小查询。

如果多个用户在同一毫秒点赞，Score 可能相同，此时 Redis 根据 Member 的字典序进行排序，不能保证严格的实际点击先后顺序。

### 6.2 Redis 与 MySQL 查询顺序不一致

这是本章节一个值得注意的工程细节。

假设 Redis 按点赞时间返回：

```text
[8, 3, 5, 1, 9]
```

随后执行：

```sql
SELECT *
FROM tb_user
WHERE id IN (8, 3, 5, 1, 9);
```

MySQL 可能返回：

```text
[1, 3, 5, 8, 9]
```

原因是 WHERE IN 只负责筛选数据，不负责保证查询结果的顺序。

解决方案一：MySQL ORDER BY FIELD。

```sql
SELECT id, nick_name, icon
FROM tb_user
WHERE id IN (8, 3, 5, 1, 9)
ORDER BY FIELD(id, 8, 3, 5, 1, 9);
```

FIELD 返回指定值在列表中的位置，从而按照 Redis 返回的 ID 顺序排序。

如果通过 MyBatis-Plus 拼接 SQL，应确保 ID 已安全转换为数字，不能直接拼接不可信字符串。

解决方案二：Java Map 恢复顺序。

```text
Redis 有序 ID 列表
    ↓
MySQL 批量查询用户
    ↓
转换为 Map<Long, User>
    ↓
按照 Redis ID 列表依次从 Map 取出用户
    ↓
得到正确顺序的用户列表
```

两种方法均可。

MySQL 方案更加直接，但依赖 MySQL 特有函数。

Java Map 方案不依赖特定数据库，具有更好的可移植性。

对于只查询五位用户的业务，两者的性能差异不需要重点考虑。

## 7. Redis CLI 调试命令

```redis
# 查看点赞关系的数据类型
TYPE blog:liked:4

# 查询所有点赞用户及时间戳
ZRANGE blog:liked:4 0 -1 WITHSCORES

# 查询最早点赞的五位用户
ZRANGE blog:liked:4 0 4

# 查询最近点赞的五位用户
ZREVRANGE blog:liked:4 0 4

# 查询点赞用户数量
ZCARD blog:liked:4

# 判断用户是否点赞
ZSCORE blog:liked:4 1001

# 查看 Key 的内存占用
MEMORY USAGE blog:liked:4

# 查看底层编码
OBJECT ENCODING blog:liked:4
```

## 8. 当前课程方案存在的问题

### 8.1 并发安全问题

最开始认为点赞业务比较简单，不涉及类似秒杀的一人一单并发问题。

但实际上，当前实现仍然存在竞争窗口。

假设初始点赞数为 10，用户 1001 尚未点赞，同时发出两个请求：

| 线程 A | 线程 B |
|---|---|
| ZSCORE：未点赞 | ZSCORE：未点赞 |
| MySQL liked + 1 | MySQL liked + 1 |
| ZADD 用户 1001 | ZADD 用户 1001 |

最终结果：

```text
MySQL 点赞数量：12
Redis 新增点赞用户：1
```

虽然 ZSet 的 Member 不会重复，但数据库点赞数量已经增加两次。

说明：

单条 Redis 命令具有原子性，不代表跨 Redis 和 MySQL 的整个业务流程具有原子性。

可以参考秒杀模块，按照 blogId + userId 作为锁粒度进行并发控制，但分布式锁仍然不能解决数据库更新成功后 Redis 写入失败的问题。

### 8.2 Redis 与 MySQL 一致性问题

假设 MySQL 点赞数量更新成功，但 Redis 执行 ZADD 时失败。

```text
MySQL：点赞数已经增加
Redis：没有对应用户的点赞记录
```

此时再次点击点赞按钮，仍可能被判断为尚未点赞。

单纯使用 Spring 的 @Transactional 也不能保证 MySQL 和 Redis 操作共同回滚。

### 8.3 Redis 内存成本

当前设计中，每一条点赞关系都需要保存一个用户 ID。

如果一个 Blog 有 10000 个点赞，那么就需要保存 10000 个用户 ID。

如果整个系统拥有大量 Blog，所有点赞关系都会累计到 Redis 内存中。

以每条关系占用 64 字节为教学估算：

| 点赞关系总数 | 估算内存 |
|---:|---:|
| 1 万 | 640 KB |
| 100 万 | 64 MB |
| 1000 万 | 640 MB |
| 1 亿 | 6.4 GB |
| 10 亿 | 64 GB |

以上仅为数量级估算，并非 Redis Set 或 ZSet 的固定内存占用。

实际内存成本受到数据类型、底层编码、成员长度、Redis 版本、内存碎片和副本数量等因素影响。

ZSet 还需要维护 Score 和排序结构，实际占用可能明显高于简单 Set。

应使用 MEMORY USAGE 等命令进行实际测量。

### 8.4 点赞关系丢失问题

当前 MySQL 只保存点赞总数，Redis 保存具体点赞关系。

如果 Redis 中的数据丢失：

- MySQL 仍然知道有多少个点赞。
- 系统无法知道具体是哪些用户点赞。
- 无法正确恢复 isLike。
- 无法恢复点赞排行榜。

因此，在当前方案中，Redis 已经不仅仅是普通缓存，而是承担了部分业务数据存储职责。

不能随意为点赞关系设置 TTL，也不能认为数据丢失后可以直接从 MySQL 恢复。

---

# Part II：工程架构扩展与思考

> 以下方案来自课程之外的工程讨论，目前尚未在黑马点评中实现。

## 9. 重新设计点赞数据的存储职责

如果考虑真实工程中的数据可靠性，可以让 MySQL 保存完整点赞关系，让 Redis 专门负责快速查询和排行榜。

整体思想：

```text
MySQL：业务事实来源
Redis：查询加速与排行榜
```

MySQL 负责：

- 用户与笔记的点赞关系。
- 点赞总数。
- 点赞时间。
- 点赞状态。
- 状态变更版本。

Redis 负责：

- 快速获取点赞排行榜。
- 缓存高频查询结果。
- 必要时提供其他查询加速。

相比课程原始方案，这样即使 Redis 数据丢失，也能够根据 MySQL 重新构建排行榜。

## 10. MySQL 点赞关系表

可以新增一张点赞关系表：

```text
tb_blog_like
```

示意结构：

| blog_id | user_id | liked | liked_at | version |
|---:|---:|---:|---|---:|
| 4 | 1001 | 1 | 13:01:00 | 17 |
| 4 | 1002 | 1 | 13:02:00 | 3 |
| 4 | 1003 | 0 | NULL | 18 |

字段说明：

- blog_id：笔记 ID。
- user_id：用户 ID。
- liked：当前是否点赞。
- liked_at：当前有效点赞的时间。
- version：当前点赞关系的状态版本。

建立联合唯一索引：

```sql
UNIQUE (blog_id, user_id)
```

确保一个用户与一篇笔记之间只有一条点赞关系记录。

用户取消点赞时，可以更新 liked 状态，而不是直接删除整条记录，以保留版本号。

需要注意，联合唯一索引仅保证关系记录不重复。

如果需要严格保证点赞状态切换、版本递增与点赞总数更新的并发正确性，还需要在事务中使用行锁或原子条件更新。

## 11. 为什么需要 Transactional Outbox？

### 11.1 直接更新 Redis 存在的问题

假设现在将 MySQL 作为点赞业务的主要数据来源。

业务执行流程：

```text
MySQL 保存点赞关系
    ↓
MySQL 更新点赞数量
    ↓
MySQL 事务提交
    ↓
更新 Redis 排行榜
```

问题是：

如果 MySQL 已经提交成功，但 Java 服务在更新 Redis 之前突然宕机，那么 Redis 将无法得知这次点赞变化。

即使改为通过 Redis Stream 发送消息，MySQL 提交与 XADD 仍然是两个独立操作，也存在相同的故障窗口。

### 11.2 Outbox 的核心思想

Transactional Outbox 可以理解为存放在 MySQL 中的一张待办事件表。

在同一个 MySQL 事务中完成：

1. 更新点赞关系。
2. 更新点赞总数。
3. 插入一条需要更新 Redis 的事件。

示意代码：

```java
@Transactional
public void changeBlogLike(Long blogId, Long userId) {

    // 1. 修改点赞关系
    updateBlogLikeRelation(blogId, userId);

    // 2. 根据真实状态变化更新点赞数量
    updateBlogLikeCount(blogId);

    // 3. 保存待处理的排行榜更新事件
    saveLikeOutboxEvent(blogId, userId);
}
```

以上为教学伪代码，不是当前项目实际实现。

三个操作全部属于 MySQL，因此可以放入同一个数据库事务。

只要事务提交成功，业务数据和对应的待处理事件就会一起保存。

如果事务失败，三个操作一起回滚。

### 11.3 Outbox 数据表

示意结构：

```text
tb_like_outbox
```

| event_id | blog_id | user_id | liked | version | status |
|---:|---:|---:|---:|---:|---|
| 501 | 4 | 1001 | 1 | 17 | PENDING |
| 502 | 4 | 1001 | 0 | 18 | PENDING |

实际工程中还可以保存：

- 点赞时间。
- 事件创建时间。
- 重试次数。
- 下次重试时间。
- 错误信息。
- 处理完成时间。

Outbox 不需要特殊的数据库组件，本质上就是一张具有业务约定的普通数据库表。

## 12. 基于 Outbox 的异步点赞架构

最简单的版本不需要额外引入 Redis Stream。

```text
HTTP 请求线程
    ↓
开启 MySQL 事务
    ├── 更新点赞关系
    ├── 更新点赞数量
    └── 插入 Outbox 事件
    ↓
事务提交
    ↓
返回用户操作成功

--------------------------------

后台消费者线程
    ↓
查询 Outbox 未处理事件
    ↓
根据事件状态更新 Redis ZSet
    ↓
Redis 更新成功
    ↓
将 Outbox 事件标记为已处理
    ↓
继续处理其他事件
```

后台任务可以定期查询：

```sql
SELECT *
FROM tb_like_outbox
WHERE status = 'PENDING'
ORDER BY event_id
LIMIT 100;
```

处理成功后更新任务状态：

```sql
UPDATE tb_like_outbox
SET status = 'PROCESSED'
WHERE event_id = ?;
```

这与之前学习的 Redis Stream 消费者具有相似的设计思路。

| Redis Stream | 简易 Outbox 消费方式 |
|---|---|
| XADD | INSERT 事件 |
| XREADGROUP | SELECT 未处理事件 |
| XACK | UPDATE 事件处理状态 |
| Pending List 恢复 | 重新查询未处理事件 |

但两者并不完全等价。

Redis Stream 本身提供消费者组、消息分配和 PEL 等机制，而使用 MySQL Outbox 时，任务认领、并发消费和重试机制需要自己设计。

### 12.1 为什么能够减少消息丢失？

| 故障发生时机 | 结果 |
|---|---|
| MySQL 事务提交前 | 点赞关系、点赞数量、事件一起回滚 |
| MySQL 事务提交后 | Outbox 事件已经持久化 |
| Redis 更新前宕机 | 重启后继续处理 Outbox |
| Redis 更新后、事件确认前宕机 | 可能重复执行同一事件 |

Outbox 主要解决业务提交成功之后，更新通知丢失的问题。

它并不能保证一条消息只执行一次，因此仍然需要消费幂等性。

## 13. 消费幂等性

这与之前优惠券秒杀业务中的消费幂等性类似。

假设：

```text
消费者读取 Outbox 事件
    ↓
成功更新 Redis
    ↓
尚未标记事件完成
    ↓
Java 服务宕机
```

服务重启之后，该事件仍然处于 PENDING 状态，因此可能再次执行。

所以事件应该记录变更后的明确状态：

```text
liked = true
```

或者：

```text
liked = false
```

而不是简单记录：

```text
切换当前点赞状态
```

如果同一个点赞事件执行两次：

```redis
ZADD blog:liked:4 1796706000000 1001
ZADD blog:liked:4 1796706000000 1001
```

只要使用相同的 Member 和原始 Score，重复执行不会产生新的成员，也不会改变最终排序。

取消点赞同样如此：

```redis
ZREM blog:liked:4 1001
ZREM blog:liked:4 1001
```

最终结果仍然是该用户不在点赞列表中。

需要注意，这只能解决相同事件重复执行的问题，不能解决不同事件乱序执行的问题。

## 14. 消息乱序问题

### 14.1 问题产生原因

用户连续执行两次操作：

```text
第一次：点赞
第二次：取消点赞
```

MySQL 最终状态：

```text
未点赞
```

但是异步消息在重试或多消费者场景中可能乱序执行。

正常执行顺序：

```text
ZADD 用户
    ↓
ZREM 用户
    ↓
最终未点赞
```

错误执行顺序：

```text
ZREM 用户
    ↓
ZADD 用户
    ↓
最终已点赞
```

虽然两条消息都被成功处理，但是 Redis 最终状态与 MySQL 不一致。

所以：

消息没有丢失，并不代表业务结果一定正确。

## 15. 使用版本号解决消息乱序

为同一个 `(blogId, userId)` 的每一次状态变更分配一个递增版本号。

例如：

| MySQL 提交顺序 | 操作 | 版本 |
|---|---|---:|
| 第一次 | 点赞 | 17 |
| 第二次 | 取消点赞 | 18 |

每条 Outbox 事件中都携带：

```text
blogId
userId
liked
likedAt
version
```

其中：

- likedAt 用于排行榜排序。
- version 用于判断消息的新旧。

两个字段解决的是不同的问题。

### 15.1 Redis 如何保存版本号？

除了原有 ZSet：

```text
Key: blog:liked:4
Member: 1001
Score: 点赞时间戳
```

还可以使用 Hash 保存已经处理的版本：

```text
Key: blog:liked:version:4
Field: 1001
Value: 18
```

当消费者收到一条新事件时，首先比较事件版本与 Redis 已记录版本。

```java
// 教学伪代码
if (eventVersion <= redisVersion) {

    // 忽略重复消息或过时消息
    return;
}

if (event.isLiked()) {

    // 添加点赞关系

} else {

    // 移除点赞关系
}

// 保存已处理的最新版本
saveVersion(eventVersion);
```

假设版本 18 的取消点赞消息先到达。

| 消息到达顺序 | Redis 操作 | 最终状态 |
|---|---|---|
| 版本 18：取消点赞 | ZREM，记录版本 18 | 未点赞 |
| 版本 17：点赞 | 版本过旧，忽略 | 未点赞 |
| 版本 18：重复消息 | 版本相同，忽略 | 未点赞 |

即使消息乱序，也不会让旧状态覆盖新状态。

### 15.2 为什么取消点赞后还需要保留版本？

取消点赞后，ZSet 中已经没有对应用户。

但是如果同时删除版本记录，那么迟到的旧点赞消息到达时，就无法判断这条消息是否过时。

因此：

```text
点赞关系可以删除
最新处理版本需要保留
```

这种状态记录也意味着额外的存储成本。

### 15.3 为什么这里又需要 Lua？

如果版本判断、修改 ZSet、保存版本是三个独立操作，那么多个消费者同时执行时，仍然可能出现并发问题。

因此应使用 Lua 脚本将以下步骤放入同一次原子执行：

```text
读取 Redis 中的最新版本
    ↓
比较事件版本
    ↓
旧版本或重复版本？
    ├── 是：直接返回
    └── 否：
         ↓
        执行 ZADD 或 ZREM
         ↓
        更新最新版本
```

这里再次使用了秒杀模块中学习过的 Lua 原子执行机制。

需要保证版本比较能够准确处理版本值，并注意 Redis Lua 的原子执行不等同于失败自动回滚。

## 16. Outbox 是否还需要结合消息队列？

当前扩展方案可以进一步分为两个版本。

### 16.1 简单版本

```text
MySQL 点赞事务
    ↓
Outbox
    ↓
后台线程轮询
    ↓
直接更新 Redis
    ↓
标记事件完成
```

优点：

- 实现相对简单。
- 不需要额外消息中间件。
- 便于理解事务与异步更新的关系。

不足：

- 需要轮询数据库。
- 多消费者任务认领需要额外设计。
- 大量事件可能增加数据库压力。

### 16.2 结合 Redis Stream 或其他消息队列

```text
MySQL 点赞事务
    ↓
Outbox
    ↓
后台消息发布任务
    ↓
Redis Stream / RabbitMQ / Kafka
    ↓
排行榜消费者
    ↓
更新 Redis
    ↓
确认消息
```

适合进一步扩展多消费者、不同服务之间的消息传递以及异步业务解耦。

但是 Outbox 投递、消息确认、消费者处理结果之间仍然存在故障窗口。

实际工程需要设计可靠的发布确认、重复投递、消费幂等和必要的重新投递机制。

不能仅仅因为引入了消息队列，就认为消息可靠性问题已经全部解决。

## 17. 与优惠券异步秒杀的对比

这是本次扩展讨论中比较有意思的一点。

两个业务都使用异步处理，但数据更新方向相反。

### 优惠券秒杀

```text
用户请求
    ↓
Redis Lua 判断资格并预扣库存
    ↓
Redis Stream
    ↓
后台消费者
    ↓
MySQL 创建订单
```

主要目标：

- 快速判断购买资格。
- 拦截大量无效秒杀请求。
- 缓解 MySQL 同步处理压力。

### MySQL 优先的点赞方案

```text
用户请求
    ↓
MySQL 保存点赞关系
    ↓
MySQL Outbox
    ↓
后台消费者
    ↓
Redis 更新排行榜
```

主要目标：

- 持久化完整业务关系。
- 保证业务数据可以恢复。
- 避免异步更新事件丢失。
- 提供快速排行榜查询。

| 对比 | 异步秒杀 | 扩展点赞方案 |
|---|---|---|
| 优先写入 | Redis | MySQL |
| 异步写入 | MySQL | Redis |
| 消息载体 | Redis Stream | MySQL Outbox |
| 原子执行范围 | Redis Lua | MySQL 事务 |
| 幂等判断 | 业务订单 ID | 事件状态及版本号 |
| 返回成功含义 | 获得抢购资格 | MySQL 点赞事务已提交 |
| 允许暂时延迟 | 正式订单创建 | 排行榜更新 |

技术架构并不是固定的。

应该根据具体业务对性能、可靠性和一致性的要求，决定数据更新顺序。

## 18. 这套方案是否真的解决了 Redis 内存问题？

不一定。

如果将所有点赞关系写入 MySQL，同时仍然将所有关系写入 Redis ZSet，并且为每个用户额外保存版本记录，那么 Redis 的内存占用反而可能更大。

| 方案 | MySQL 保存内容 | Redis 保存内容 |
|---|---|---|
| 课程方案 | 点赞总数 | 全部点赞关系 |
| Outbox 扩展方案 | 点赞总数、关系、事件 | 全部点赞关系、版本 |
| 热点缓存方案 | 完整业务数据 | 热门笔记的点赞数据 |
| 前五用户缓存方案 | 完整业务数据 | 前五位用户查询结果 |

因此需要区分两个问题：

- 数据可靠性问题。
- Redis 内存成本问题。

Outbox 与版本号主要解决前者，不直接解决后者。

### 18.1 只缓存前五位点赞用户

如果业务始终只需要展示最早点赞的五位用户，其实可以直接通过 MySQL 查询：

```sql
SELECT user_id
FROM tb_blog_like
WHERE blog_id = ?
  AND liked = 1
ORDER BY liked_at ASC, user_id ASC
LIMIT 5;
```

并建立适合查询条件及排序的联合索引，例如：

```sql
INDEX (blog_id, liked, liked_at, user_id)
```

然后将前五位用户查询结果缓存到 Redis。

当某个点赞用户取消点赞时，可以使对应排行榜缓存失效，再重新查询 MySQL。

这样不需要将所有点赞用户保存在 Redis 中。

但是仍然需要设计缓存更新、失效和并发重建机制。

### 18.2 Redis Bitmap

另一种可以考虑的数据结构是 Bitmap。

使用一个 bit 表示一个用户是否点赞：

```text
用户 ID 作为 offset
0：未点赞
1：已点赞
```

如果用户编号连续，并且点赞关系足够密集，Bitmap 可以非常节省空间。

但是如果用户 ID 很大且稀疏，就可能产生大量无用空间。

同时 Bitmap 无法直接保存点赞时间及排行榜排序。

因此它不是当前 ZSet 方案的直接替代品。

## 19. 不同架构方案的选择

| 方案 | 实现复杂度 | 数据可靠性 | Redis 内存成本 |
|---|---|---|---|
| Redis Set + MySQL 总数 | 低 | 依赖 Redis 点赞数据 | 保存全部关系 |
| Redis ZSet + MySQL 总数 | 低 | 依赖 Redis 点赞数据 | 全部关系及 Score |
| MySQL 点赞关系表 | 较低 | 较高 | 无额外点赞缓存 |
| MySQL + Redis 热点缓存 | 中 | 较高 | 可以控制 |
| MySQL + Outbox + ZSet | 较高 | 可恢复异步更新 | 可能进一步增加 |
| Outbox + MQ + 版本控制 | 高 | 支持更复杂的消息恢复 | 取决于缓存设计 |

并不是所有点赞业务都需要实现最后一种复杂方案。

对于普通中小型业务，MySQL 点赞关系表配合联合索引，可能已经能够满足需求。

只有当业务规模、访问频率、数据可靠性要求或跨服务协作复杂度提高时，才有必要进一步引入异步消息机制。

工程设计应该根据实际问题逐步演进，而不是为了使用某种技术而使用技术。

---

## 20. 本章节知识点总结

| 技术 | 解决的问题 |
|---|---|
| Redis Set | 点赞关系去重与成员判断 |
| Redis ZSet | 点赞关系及时间排序 |
| ZSCORE | 判断当前用户是否点赞 |
| ZRANGE | 获取有序点赞用户 |
| @TableField(exist = false) | 动态返回非数据库字段 |
| MySQL IN 查询 | 批量查询用户 |
| ORDER BY FIELD | 保持 Redis 排序 |
| MySQL 联合唯一索引 | 防止重复关系记录 |
| MySQL 事务 | 保证数据库内部操作一致 |
| Transactional Outbox | 避免业务提交后更新事件丢失 |
| 消费幂等性 | 避免重复事件影响业务 |
| 版本号 | 防止旧消息覆盖新状态 |
| Lua | 原子执行版本判断及 Redis 更新 |
| 最终一致性 | 允许数据库与缓存暂时存在差异 |
| 热点缓存 | 控制 Redis 内存使用成本 |

## 21. 面试复习问题

1. 为什么仅在 Blog 表中保存 liked 字段不能实现一人一赞？
2. 为什么点赞关系适合使用 Redis Set？
3. 为什么展示点赞用户排行榜需要 ZSet？
4. ZSet 的 Member 和 Score 分别保存什么？
5. 为什么 MySQL WHERE IN 无法保证 Redis 的查询顺序？
6. 如何通过 ORDER BY FIELD 或 Java Map 恢复顺序？
7. 为什么 Set 或 ZSet 自带去重能力，却不能保证整个点赞业务的并发安全？
8. 如果 MySQL 更新成功但 Redis 更新失败，会发生什么？
9. 当前课程方案为什么不能随意删除点赞 Key？
10. 如何降低大量点赞关系带来的 Redis 内存成本？
11. Transactional Outbox 是什么？
12. 为什么 MySQL 事务提交后直接发送消息存在消息丢失风险？
13. Outbox 如何保证业务数据和待发送事件同时提交？
14. 消息重复和消息乱序有什么区别？
15. 为什么事件应该记录最终状态，而不是简单记录一次状态切换？
16. 为什么点赞时间和消息版本号需要分别保存？
17. 为什么取消点赞后仍然需要保留版本号？
18. 为什么版本比较与 Redis 更新需要通过 Lua 原子执行？
19. 为什么 Outbox 不一定需要额外的消息队列？
20. 为什么使用 Outbox 并不能直接解决 Redis 内存成本问题？

## 22. 学习总结

点赞功能表面上只是一个简单的数据库加减操作，但随着业务需求逐步增加，会引出多个不同层次的工程问题：

```text
点赞数量更新
    ↓
一人一赞
    ↓
点赞关系存储
    ↓
当前用户点赞状态
    ↓
点赞用户排行榜
    ↓
Redis 与 MySQL 数据一致性
    ↓
业务数据持久化
    ↓
异步更新事件可靠性
    ↓
消息重复与乱序
    ↓
存储成本和架构取舍
```

本章节的重要收获不是将简单点赞业务强行设计成复杂的分布式系统，而是理解每一种技术分别解决了什么问题。

尤其需要记住：

- Outbox 解决业务提交之后的更新事件丢失问题。
- 消费幂等性解决相同事件重复执行的问题。
- 版本号解决不同事件乱序执行的问题。
- Lua 解决多个 Redis 操作之间的原子性问题。
- 热点缓存解决部分数据的内存成本问题。

这些机制可以组合使用，但不能相互替代。

当前黑马点评继续保留课程中的 Redis ZSet 实现。

MySQL 点赞关系表、Outbox、版本控制及可靠消息架构作为后续独立项目的技术储备，暂不进行实际改造。

本笔记依据课程需求、当前实现讨论和工程扩展分析整理。代码片段用于复习核心逻辑，扩展架构尚未实现或进行专项测试。