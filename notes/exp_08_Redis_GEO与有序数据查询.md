# Redis GEO 附近商户搜索与有序数据查询

> TASK07-EXT · 黑马点评 Redis 实战学习笔记
>
> 学习日期：2026-12-09  
> 核心技术：Redis GEO、MyBatis-Plus 分页、HashMap、批量查询  
> 扩展知识：地图 SDK、地理坐标、数据库与 JVM 的计算职责分配

---

# Part I：课程业务实现

## 1. 业务需求

实现按照商户类型查询附近商户的功能。

前端请求示例：

```http
GET /api/shop/of/type?typeId=1&current=2&x=120.149993&y=30.334229
```

请求参数：

| 参数 | 含义 |
|---|---|
| typeId | 商户类型 |
| current | 当前页码 |
| x | 用户所在位置的经度 |
| y | 用户所在位置的纬度 |

根据是否传入经纬度，采用两种不同的查询方式：

- 未传入完整经纬度：使用 MySQL 普通分类分页。
- 传入经纬度：使用 Redis GEO 搜索附近商户，按照距离升序排列并分页。

最终都向前端返回当前页的 Shop 列表。

## 2. Redis GEO 数据结构

Redis GEO 用于保存地理坐标，并提供距离计算、范围搜索等功能。

其底层基于 Sorted Set，通过地理坐标编码实现空间位置存储与检索。

当前项目按照商户类型分别建立 GEO 集合。

```text
Key: shop:geo:{typeId}
Member: shopId
Location: longitude, latitude
```

例如：

```redis
GEOADD shop:geo:1 120.15 30.28 101
GEOADD shop:geo:1 120.16 30.29 102

GEOADD shop:geo:2 120.17 30.30 201
```

这样，查询某个类型的附近商户时，只需要搜索对应的 GEO 集合。

### 2.1 常用命令

| 命令 | 作用 |
|---|---|
| GEOADD | 添加或更新地理坐标 |
| GEOPOS | 查询指定成员的地理坐标 |
| GEODIST | 计算两个成员之间的距离 |
| GEOSEARCH | 搜索指定地理范围内的成员 |
| GEOSEARCHSTORE | 将搜索结果保存到另一个集合 |
| ZREM | 删除 GEO 集合中的成员 |

注意 GEOADD 的参数顺序：

```redis
GEOADD key longitude latitude member
```

经度在前，纬度在后。

Redis GEO 支持的坐标范围：

- 经度：-180° 至 180°。
- 纬度：约 -85.05112878° 至 85.05112878°。

## 3. GEO 数据初始化

原始商户数据保存在 MySQL 的 tb_shop 表中。

需要通过独立测试方法，将商户地理坐标导入 Redis。

初始化流程：

```text
查询 MySQL 全部商户
        ↓
按照 typeId 分组
        ↓
读取商户 ID、经度、纬度
        ↓
构造 GeoLocation
        ↓
批量写入对应 GEO 集合
```

MySQL 保存商户完整业务信息，Redis 只保存用于地理搜索的商户 ID 和坐标信息。

GEO 初始化属于当前教学项目的数据准备工作，不需要每次应用启动时重新执行。

实际工程中，如果商户新增、下架、变更分类或者修改坐标，还需要维护对应的 GEO 数据。

## 4. 商户查询的两条业务分支

当前核心方法：

```java
public Result queryShopByType(
        Integer typeId,
        Integer current,
        Double x,
        Double y
)
```

整体执行流程：

```text
用户请求商户列表
        ↓
判断是否传入完整经纬度
        │
        ├── 否
        │    ↓
        │   MySQL 分类分页
        │    ↓
        │   返回 Shop List
        │
        └── 是
             ↓
            Redis GEO 搜索
             ↓
            按距离排序
             ↓
            截取当前页商户 ID
             ↓
            MySQL IN 批量查询
             ↓
            恢复 Redis 原有顺序
             ↓
            填充距离信息
             ↓
            返回 Shop List
```

## 5. 分支 A：MySQL 普通分页

当前代码：

```java
if (x == null || y == null) {
    Page<Shop> shopPage = query()
            .eq("type_id", typeId)
            .page(new Page<>(current, DEFAULT_PAGE_SIZE));

    return Result.ok(shopPage.getRecords());
}
```

假设当前查询第二页，每页五条，MyBatis-Plus 分页插件会生成类似以下 SQL：

```sql
SELECT *
FROM tb_shop
WHERE type_id = 1
LIMIT 5, 5;
```

其中：

- 第一个 5：OFFSET，跳过五条记录。
- 第二个 5：LIMIT，最多查询五条记录。

需要注意，MyBatis-Plus 的 Page 并不是先将所有数据库记录加载到 JVM 中，再截取当前页。

分页插件会修改 SQL，由数据库直接完成分页，并将当前页查询结果封装到 Page 对象中。

Page 对象还可以保存：

- 当前页码。
- 每页大小。
- 总记录数量。
- 总页数。
- 当前页记录。

当前项目最终只通过 getRecords() 返回商户列表，并没有将整个 Page 对象返回前端。

此外，没有明确 ORDER BY 的普通 SQL 分页不保证稳定的记录顺序。正式工程中应根据业务需求指定确定的排序规则。

## 6. 分支 B：Redis GEO 附近搜索

### 6.1 GEOSEARCH

以用户坐标为中心，搜索五公里以内的指定类型商户。

```redis
GEOSEARCH shop:geo:1
FROMLONLAT 120.149993 30.334229
BYRADIUS 5000 m
ASC
COUNT 10
WITHDIST
```

参数说明：

| 参数 | 作用 |
|---|---|
| FROMLONLAT | 指定搜索中心经纬度 |
| BYRADIUS 5000 m | 搜索半径五千米 |
| ASC | 按距离从近到远排序 |
| COUNT 10 | 最多返回十条结果 |
| WITHDIST | 同时返回距离信息 |

Redis 返回的结果已经按照距离排列，因此后续 Java 不需要重新计算距离或重新排序。

需要明确指定 ASC，不能依赖默认返回顺序。

另外，不使用 COUNT 的 ANY 选项，避免为了提前结束搜索而无法保证得到最近的指定数量商户。

### 6.2 GEOSEARCH 如何分页？

与 SQL 不同，GEOSEARCH 支持限制返回数量，但没有直接对应 SQL OFFSET 的参数。

因此需要先查询从第一页到当前页的全部必要结果，然后由 Java 截取当前页。

```java
long from = (current - 1L) * DEFAULT_PAGE_SIZE;
long end = (long) current * DEFAULT_PAGE_SIZE;
```

假设每页五条：

| 当前页 | from | end | Redis 最多返回 | Java 保留 |
|---|---:|---:|---:|---|
| 第1页 | 0 | 5 | 5条 | 第1～5条 |
| 第2页 | 5 | 10 | 10条 | 第6～10条 |
| 第3页 | 10 | 15 | 15条 | 第11～15条 |

例如第二页：

```text
Redis 返回：

[1, 2, 3, 4, 5, 6, 7, 8, 9, 10]

Java 跳过前五条：

[6, 7, 8, 9, 10]
```

后续只需要查询当前页的五个商户 ID。

如果附近商户数量小于等于 from，说明当前页已经没有数据。

```java
if (geoResults == null || geoResults.size() <= from) {
    return Result.ok(Collections.emptyList());
}
```

### 6.3 为什么不需要 Page？

此时 Redis 搜索结果已经决定了商户顺序，Java 截取逻辑已经确定了当前页的商户 ID。

MySQL 只需要根据这些 ID 查询完整商户信息。

如果再次使用 Page 分页，就可能对已经截取过的数据进行二次分页，导致结果错误。

核心知识：

分页是一种数据查询策略，而 Page 只是 MyBatis-Plus 提供的数据库分页工具。

只要已经获得正确的当前页数据，就可以直接返回 List。

如果前端需要总记录数、总页数等分页信息，也可以根据实际需求自行封装返回对象。

### 6.4 GEO 分页与 Feed 流滚动分页的区别

| 对比 | GEO 分页 | Feed 流滚动分页 |
|---|---|---|
| 排序依据 | 地理距离 | 发布时间戳 |
| 查询参数 | current、size | minTime、offset、size |
| 分页依据 | 排名位置 | 时间戳游标 |
| 实现方式 | COUNT + Java 截取 | Score 范围查询 |
| 深分页开销 | COUNT 随页码增加 | 从指定时间戳继续查询 |

当前 GEO 分页本质上仍然属于基于位置的分页。

如果两次查询之间商户新增、删除或位置发生变化，仍然可能出现重复或遗漏。

因此不能将 GEO 分页与之前学习的 Feed 流游标分页混为一谈。

---

## 7. Redis 查询结果的数据处理

Redis GEO 同时返回商户 ID 和距离。

例如：

```text
[
    ["8",  "120.5"],
    ["3",  "350.2"],
    ["12", "560.8"]
]
```

当前项目将结果拆分为两个集合：

```java
List<Long> shopIds = new ArrayList<>();

Map<Long, Double> shopDistances = new HashMap<>();
```

分别承担不同职责。

### shopIds：保存有序商户 ID

```text
[8, 3, 12]
```

用于：

- 批量查询 MySQL。
- 保存 Redis 原有距离顺序。
- 后续恢复完整商户对象的顺序。

### shopDistances：保存 ID 与距离的映射

```text
{
    8: 120.5,
    3: 350.2,
    12: 560.8
}
```

用于根据商户 ID 快速获取距离。

这里体现了 List 与 HashMap 的不同用途：

- List 保存元素顺序。
- HashMap 保存 Key 与 Value 的映射关系。

HashMap 本身不需要保证顺序，因为真正的顺序由 shopIds 保存。

## 8. 查询 MySQL 完整商户信息

使用 MyBatis-Plus 批量查询：

```java
List<Shop> shops = query()
        .in("id", shopIds)
        .eq("type_id", typeId)
        .list();
```

对应 SQL：

```sql
SELECT *
FROM tb_shop
WHERE id IN (8, 3, 12)
AND type_id = 1;
```

这里增加 type_id 条件，是为了避免 Redis 中存在已经过时的商户分类信息。

使用批量查询可以避免循环执行 SQL，减少数据库访问次数。

但是 SQL 中的 IN 只负责筛选数据，并不保证返回顺序与传入的 ID 顺序一致。

因此还需要恢复 Redis 的排序结果。

## 9. 使用 HashMap 恢复原始顺序

当前 GEO 模块没有使用之前点赞排行榜中的 ORDER BY FIELD，而是在 Java 中恢复原始顺序。

### 9.1 将商户 List 转换为 Map

当前项目使用 Java Stream API：

```java
Map<Long, Shop> shopsById = shops.stream()
        .collect(Collectors.toMap(
                Shop::getId,
                Function.identity()
        ));
```

其中：

- Shop::getId：获取 Shop 的 ID 作为 Key。
- Function.identity()：将 Shop 对象本身作为 Value。

等价于：

```java
Map<Long, Shop> shopsById = new HashMap<>();

for (Shop shop : shops) {
    shopsById.put(shop.getId(), shop);
}
```

转换结果：

```text
{
    3: Shop对象3,
    8: Shop对象8,
    12: Shop对象12
}
```

### 9.2 遍历 Redis 原始 ID 列表

```java
List<Shop> nearbyShops = new ArrayList<>();

for (Long shopId : shopIds) {
    Shop nearbyShop = shopsById.get(shopId);

    if (nearbyShop != null) {
        nearbyShop.setDistance(
                shopDistances.get(shopId)
        );

        nearbyShops.add(nearbyShop);
    }
}
```

由于 shopIds 已经按照距离排序，只需要按照它的顺序逐个从 Map 中获取 Shop 对象即可。

最终得到：

```text
Shop 8  —— 120.5m
Shop 3  —— 350.2m
Shop 12 —— 560.8m
```

这里并没有重新进行排序，而是在恢复一个已经存在的顺序。

如果 Redis 中存在已经删除的商户 ID，MySQL 查询可能无法返回对应对象，因此需要进行非空判断。

这种处理可以避免空指针异常，但可能导致当前页少于预期记录数。

## 10. GEO 底层兼容封装

当前项目使用的 Spring Data Redis 版本较旧，根据现有代码注释，尚未提供所需的 GEOSEARCH 高层封装接口。

因此 Codex 提取了：

```java
private List<?> searchNearbyShops(...)
```

该方法的主要职责：

1. 将 GEOSEARCH 命令参数组织为 String 数组。
2. 使用 StringRedisSerializer 转换为 byte[][]。
3. 获取底层 LettuceConnection。
4. 直接执行 GEOSEARCH 命令。
5. 使用 NestedMultiOutput 解析嵌套响应。

整体调用关系：

```text
ShopServiceImpl
        ↓
StringRedisTemplate
        ↓
LettuceConnection
        ↓
Redis Server
        ↓
返回 GEO 搜索结果
```

由于底层返回 byte[]，业务代码还需要进行反序列化和类型转换。

```text
byte[] → String → Long / Double
```

这部分属于 SDK 兼容适配层，不是 GEO 业务本身的重点。

只需要理解为什么存在这层封装，不需要记忆所有 Lettuce API。

如果后续升级 Spring Data Redis，可以重新评估是否使用更加简洁的高层 GEO API。

---

# Part II：引申知识与工程思考

## 11. ORDER BY FIELD 与 Java HashMap 的区别

此前在点赞用户排行榜中，我们使用 MySQL 的 ORDER BY FIELD 恢复 Redis 返回的顺序。

而当前 GEO 模块使用 Java HashMap。

这两种方案都可以解决同一个问题：

已经拥有一个有序 ID 列表，但需要通过 MySQL 查询完整业务对象。

假设 Redis 返回：

```text
[8, 3, 12, 5, 9]
```

### 11.1 方案 A：MySQL ORDER BY FIELD

```sql
SELECT *
FROM tb_shop
WHERE id IN (8, 3, 12, 5, 9)
ORDER BY FIELD(id, 8, 3, 12, 5, 9);
```

FIELD 函数用于返回某个值在指定参数列表中的位置。

例如：

```sql
FIELD(8, 8, 3, 12, 5, 9)  -- 1
FIELD(3, 8, 3, 12, 5, 9)  -- 2
FIELD(5, 8, 3, 12, 5, 9)  -- 4
```

数据库首先查询符合 IN 条件的记录，然后计算 FIELD 的返回值，最后根据该值进行排序。

假设数据库查询返回：

```text
[3, 5, 8, 9, 12]
```

计算排名：

| ID | FIELD 返回值 |
|---:|---:|
| 3 | 2 |
| 5 | 4 |
| 8 | 1 |
| 9 | 5 |
| 12 | 3 |

最后按照排名升序排列，得到 Redis 原始顺序。

### 11.2 为什么 ORDER BY FIELD 的额外复杂度较高？

假设实际需要查询 n 条记录。

先忽略两种方案共有的 SQL 数据查询开销，仅分析恢复顺序的额外开销。

第一步：计算 FIELD。

按照逐项匹配的简化模型，每条记录都需要在 ID 列表中寻找自己的位置。

最坏情况下，每条记录需要比较 n 次。

因此：

```text
n 条记录 × 最多 n 次匹配

时间复杂度：O(n²)
```

如果所有 ID 恰好各出现一次，并且逐项查找成功后停止，那么总比较次数约为：

```text
1 + 2 + 3 + ... + n

= n(n + 1) / 2
```

第二步：根据 FIELD 的结果排序。

常规比较排序的时间复杂度为：

```text
O(n log n)
```

合并得到简化模型：

```text
O(n² + n log n)

最终数量级：O(n²)
```

这里分析的是逐项匹配和常规比较排序的理论模型，不是对所有 MySQL 版本、优化器和执行计划的严格复杂度保证。

实际数据库查询本身也不能一概认定为 O(n)，还与索引结构、数据分布及执行计划有关。

ORDER BY FIELD 通常还无法直接利用普通索引的顺序，需要额外排序。MySQL 执行计划中可能出现 filesort，但 filesort 并不代表一定会发生磁盘排序。

### 11.3 方案 B：Java HashMap

第一步：批量查询 MySQL。

```java
List<Shop> shops = query()
        .in("id", shopIds)
        .list();
```

第二步：建立 Map。

```java
Map<Long, Shop> shopsById = new HashMap<>();

for (Shop shop : shops) {
    shopsById.put(shop.getId(), shop);
}
```

第三步：按照 Redis 的 ID 顺序组装。

```java
List<Shop> orderedShops = new ArrayList<>();

for (Long shopId : shopIds) {
    Shop shop = shopsById.get(shopId);

    if (shop != null) {
        orderedShops.add(shop);
    }
}
```

HashMap 的 put 和 get 在正常哈希分布下平均时间复杂度为 O(1)。

因此：

```text
构建 HashMap：O(n)

遍历原始 ID List：O(n)

总时间复杂度：O(n)

额外空间复杂度：O(n)
```

核心思想是用额外的内存空间换取更低的时间复杂度。

这与 LeetCode 中通过哈希表避免重复遍历的算法思路一致。

### 11.4 两种方案对比

| 对比 | ORDER BY FIELD | Java HashMap |
|---|---|---|
| 数据查询 | MySQL | MySQL |
| 恢复顺序 | MySQL | Java |
| 是否重新排序 | 是 | 否 |
| 额外时间复杂度 | 朴素分析 O(n²) | 平均 O(n) |
| JVM 额外空间 | 较少 | O(n) |
| 数据库依赖 | MySQL 特有函数 | 通用实现 |
| SQL 长度 | ID 列表需要额外出现一次 | 只需要 IN |
| 代码特点 | SQL 相对简洁 | 业务组装过程清晰 |
| 计算压力 | 集中在数据库 | 分散到应用服务器 |

对于少量数据，两种方案都可以使用。

对于已经具有确定顺序的大批量 ID 查询，HashMap 在理论复杂度和可移植性方面更有优势。

## 12. 总数据量不等于实际参与排序的数据量

这是本次讨论中特别容易混淆的知识点。

假设一篇 Blog 有 100 万个点赞，但是详情页只展示最早点赞的五位用户。

查询流程：

```text
Redis ZSet：100万条点赞关系
        ↓
ZRANGE 0 4
        ↓
返回5个有序用户ID
        ↓
MySQL IN 查询5个用户
        ↓
恢复5个用户的顺序
```

无论 Redis 中有多少点赞用户，后续参与 MySQL 查询和顺序恢复的数据量始终只有五条。

| Redis 总点赞数 | 实际查询人数 | 恢复顺序人数 |
|---:|---:|---:|
| 100 | 5 | 5 |
| 10000 | 5 | 5 |
| 1000000 | 5 | 5 |

ZRANGE 的命令时间复杂度为：

```text
O(log N + M)
```

其中：

- N：ZSet 中的总成员数量。
- M：当前查询返回的成员数量。

因此，判断是否需要使用 HashMap，应关注实际返回的数据量，而不是 Redis 中保存的总数据量。

对于点赞排行榜，只查询五个人，ORDER BY FIELD 和 HashMap 的性能差异通常不值得专门优化。

对于 GEO 查询，如果每页返回的数据从几条增加到几百条、几千条，HashMap 方案的理论优势会更加明显。

但不存在固定的性能分界线，实际选择还需要考虑调用频率、数据库负载、JVM 内存和性能测试结果。

## 13. 数据库排序与 JVM 组装的本质区别

不能因为 HashMap 的复杂度更低，就认为所有排序都应该放到 JVM 中。

需要区分两种不同的场景。

### 场景 A：产生顺序

例如查询点赞数最高的五篇 Blog：

```sql
SELECT *
FROM tb_blog
ORDER BY liked DESC
LIMIT 5;
```

如果数据库可以利用适当索引完成排序和筛选，就应该由数据库直接返回五条结果。

不应该把全部 Blog 查询到 JVM 中，再进行全量排序。

这种场景应优先发挥数据库索引、筛选和分页的能力。

### 场景 B：恢复顺序

例如 Redis 已经返回：

```text
[8, 3, 12, 5, 9]
```

MySQL 只是负责查询对应的完整业务信息。

此时不需要产生新的顺序，只需要按照原始 ID 列表重新组织数据。

因此可以使用 HashMap 高效恢复原有顺序。

核心区别：

```text
产生顺序：需要计算排名。

恢复顺序：排名已经存在，只需要按照排名组装对象。
```

后者并不需要真正执行排序算法。

## 14. 数据库与应用服务器的职责划分

在真实工程中，不仅需要考虑单次查询的时间复杂度，还需要考虑整个系统的计算资源分配。

假设多个 Spring Boot 实例共享一个 MySQL：

```text
Java Server A ──┐
Java Server B ──┼── MySQL
Java Server C ──┘
```

如果所有查询都使用 ORDER BY FIELD，那么额外的计算与排序主要由共享数据库承担。

如果采用 HashMap 恢复顺序，各个 Java 实例可以独立完成业务对象组装。

应用服务器通常比数据库更容易进行横向扩容。

因此，合理的职责划分是：

| 组件 | 擅长的工作 |
|---|---|
| MySQL | 持久化、事务、索引查询、关联查询、数据库分页 |
| Redis | 高频访问、缓存、集合运算、排行榜、地理搜索 |
| JVM | 业务判断、对象转换、数据映射、结果组装 |

并不是所有计算都应该放到 JVM，也不是所有处理都应该依赖数据库。

应该根据数据量、网络成本、索引能力和系统负载合理分配计算任务。

## 15. 统一的 Redis 有序查询业务模式

目前黑马点评已经出现三个非常相似的业务场景。

| 业务 | Redis 数据结构 | 排序依据 | MySQL 补全信息 |
|---|---|---|---|
| 点赞排行榜 | ZSet | 点赞时间 | User |
| Feed 流 | ZSet | 发布时间 | Blog |
| 附近商户搜索 | GEO | 地理距离 | Shop |

可以将它们统一抽象为：

```text
Redis 筛选并排序
        ↓
返回当前需要的有序 ID
        ↓
MySQL IN 批量查询完整信息
        ↓
Java 建立 ID 与对象的映射
        ↓
按照 Redis 原始顺序组装
        ↓
返回前端
```

这是一个通用的后端工程设计模式。

当前项目没有必要为了统一实现而重构所有历史模块。

保留点赞排行榜中的 ORDER BY FIELD，同时在 GEO 模块使用 HashMap，也有利于学习和比较两种不同的技术方案。

未来独立项目中，可以优先考虑 HashMap 恢复已有顺序，避免不必要的数据库特有函数依赖。

---

# Part III：GEO 与真实地图业务的关系

## 16. Redis GEO 不等于地图 SDK

Redis GEO 负责地理位置数据的检索与距离计算。

它可以实现：

- 附近的人。
- 附近的商户。
- 附近的攀岩馆。
- 指定范围内的位置搜索。

但是 Redis GEO 本身不能：

- 绘制地图。
- 展示道路与建筑物。
- 获取手机 GPS 定位。
- 将详细地址自动解析为经纬度。
- 提供真实道路导航。

这些功能通常需要由手机定位能力、地图 SDK 或地图服务 API 提供。

| 功能 | 对应组件 |
|---|---|
| 保存商家完整信息 | MySQL |
| 保存位置搜索索引 | Redis GEO |
| 获取用户当前位置 | 手机定位 API / 地图 SDK |
| 地址转换为经纬度 | 地理编码 API |
| 查询附近商户 | Redis GEO |
| 地图展示 | 高德、百度等地图 SDK |
| 路线规划 | 地图服务 API |

Redis GEO 返回的距离属于地理位置距离估算，不是实际步行、骑行或驾车路线距离。

## 17. 如何获取商家经纬度？

可以采用以下方法：

1. 平台录入地址，通过地图地理编码服务获得初始坐标。
2. 商家在地图上进行人工选点。
3. 商家通过现场定位辅助确认位置。
4. 平台进行人工核验和纠错。

对于攀岩馆等位于商业综合体内部的商户，还需要额外记录：

- 商场名称。
- 楼层。
- 实际入口。
- 到店指引。

经纬度负责将用户带到对应建筑附近，详细到店指引负责帮助用户找到实际门店。

不能简单依赖地图搜索结果就认为商户坐标完全准确。

同时需要注意地图服务对 POI 数据获取、存储和商业使用的授权限制。

## 18. 坐标系一致性

常见坐标系：

| 坐标系 | 典型用途 |
|---|---|
| WGS84 | GPS 原始坐标、国际通用定位 |
| GCJ-02 | 高德、腾讯等国内地图 |
| BD-09 | 百度地图 |

不同坐标系的同一个真实位置可能具有不同的经纬度数值。

Redis GEO 不会自动识别或转换这些坐标系。

因此必须保证：

```text
用户定位坐标
商户保存坐标
Redis GEO 搜索坐标
地图展示坐标
```

在使用时具有一致、明确的坐标标准。

否则可能出现附近搜索距离错误或者地图标记偏移。

## 19. ClimbHub 的未来应用设想

以下属于独立项目的技术储备，目前没有在黑马点评中实现。

未来 ClimbHub 可以实现附近攀岩馆列表与地图搜索。

基本流程：

```text
商家入驻并提交地址
        ↓
地址解析与地图选点
        ↓
商家确认坐标
        ↓
MySQL 保存商家资料
        ↓
Redis GEO 建立位置索引

----------------------------

用户打开附近岩馆页面
        ↓
前端获取当前位置
        ↓
后端执行 Redis GEO 搜索
        ↓
MySQL 批量查询完整岩馆信息
        ↓
返回有序岩馆列表与坐标
        ↓
前端列表展示或地图标记
```

可以先实现纯列表形式的附近搜索，不必一开始就接入地图 SDK。

后续需要地图展示时，再评估高德 Web JS API 等地图服务，并确认当时的免费配额、认证要求、数据使用授权和商业许可费用。

---

# Part IV：复习与总结

## 20. 当前实现存在的局限性

| 问题 | 当前状态 |
|---|---|
| GEO 数据初始化 | 独立测试方法导入 |
| 附近商户搜索 | 已实现 |
| 距离排序 | 已实现 |
| GEO 分页 | COUNT + Java 截取 |
| MySQL 批量查询 | 已实现 |
| HashMap 恢复顺序 | 已实现 |
| 商户距离填充 | 已实现 |
| GEO 自动同步 | 尚未实现 |
| 商户位置变更后的缓存一致性 | 尚未专项处理 |
| 深分页优化 | 尚未实现 |
| 地图 SDK 接入 | 尚未实现 |
| 大规模性能对比 | 尚未测试 |

当前代码中的页码合法性校验只位于 GEO 分支，普通 MySQL 分支可能绕过校验。后续可以将公共参数校验移动到分支判断之前。

另外，当前底层 GEOSEARCH 封装依赖 Lettuce 和特定的 Spring Data Redis 连接结构，未来升级依赖时需要重新检查。

## 21. Redis CLI 调试命令

```redis
# 查看 GEO 集合成员数量
ZCARD shop:geo:1

# 查看指定商户坐标
GEOPOS shop:geo:1 101

# 计算两个商户之间的距离
GEODIST shop:geo:1 101 102 m

# 查询附近商户并按距离排序
GEOSEARCH shop:geo:1 FROMLONLAT 120.15 30.28 BYRADIUS 5000 m ASC COUNT 10 WITHDIST

# 查看 GEO 集合底层类型
TYPE shop:geo:1

# 查看内存占用
MEMORY USAGE shop:geo:1
```

## 22. 面试与复习问题

1. Redis GEO 的用途是什么？底层基于什么数据结构？
2. 为什么需要按照商户类型分别建立 GEO 集合？
3. Redis GEO 与地图 SDK 有什么区别？
4. 为什么不同坐标系不能直接混合使用？
5. MyBatis-Plus Page 是在数据库中分页，还是在 JVM 中分页？
6. 为什么 GEOSEARCH 查询第二页时，需要先获取前两页的结果？
7. 为什么 GEO 查询完成后，不需要再使用 MyBatis-Plus Page？
8. SQL WHERE IN 为什么不能保证返回顺序？
9. ORDER BY FIELD 如何计算记录的排名？
10. 为什么 ORDER BY FIELD 在逐项匹配模型下具有 O(n²) 的额外开销？
11. 如何通过 HashMap 在线性时间内恢复原始顺序？
12. 为什么 Redis 总数据量不等于实际参与顺序恢复的数据量？
13. 什么情况下适合在 MySQL 中排序，什么情况下适合在 JVM 中组装？
14. GEO 分页和 Feed 流游标分页有什么区别？
15. Redis 中存在已删除商户时，如何处理？
16. 商户经纬度发生变化时，如何维护 Redis GEO 数据？

## 23. 学习总结

本章节最重要的收获不仅是掌握 Redis GEO 的基本使用，而是进一步理解不同系统组件之间的职责划分。

核心知识：

- 分页不等于 Page 对象。
- Redis 可以提前完成筛选、排序和部分分页工作。
- MySQL 可以只负责当前页完整业务数据的查询。
- WHERE IN 负责筛选，不负责保证排序。
- 已经存在的顺序不需要重新计算。
- HashMap 可以通过空间换时间，实现高效的数据映射与顺序恢复。
- 性能分析应该关注实际参与计算的数据量，而不是系统中的总数据量。
- 数据库与 JVM 应根据实际业务合理分配计算任务。
- Redis GEO 负责地理位置检索，地图 SDK 负责地图展示与相关地理服务。

最终形成通用业务模式：

```text
Redis 负责筛选、计算与排序
                ↓
MySQL 负责批量查询完整业务信息
                ↓
JVM 负责映射、转换与结果组装
                ↓
返回前端
```

这个模式可以同时应用于点赞排行榜、Feed 流、附近商户搜索，以及未来独立项目中的其他有序数据查询业务。

本笔记根据当前项目代码及学习讨论整理。时间复杂度属于理论分析，未针对 ORDER BY FIELD 与 HashMap 进行实际性能压测；地图接入及后续架构设计属于扩展知识，尚未实现。