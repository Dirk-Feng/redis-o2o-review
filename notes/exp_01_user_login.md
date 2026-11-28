# Redis Token 登录认证与双拦截器机制

## 一、传统 Session 登录与 Redis Token 登录

### 1. 传统 Session 机制

传统 Java Web 项目通常使用 Session 保存用户登录状态。

基本流程：

1. 用户提交手机号，后端生成验证码。
2. 将验证码保存到 HttpSession。
3. 用户提交验证码，后端校验。
4. 根据手机号查询数据库，完成登录或注册。
5. 将用户信息保存到 Session。
6. Tomcat 通过 Cookie 中的 JSESSIONID 识别用户后续请求。

其中：

- Cookie 保存在客户端浏览器。
- Session 保存在服务端，由 Servlet 容器管理。
- 浏览器通过 JSESSIONID 找到服务端对应的 Session。

### 2. Session 在多服务器环境下的问题

假设存在服务器 A 和服务器 B：

- 用户第一次请求被分配到 A。
- A 创建 Session，并将用户信息保存在本地。
- 第二次请求被负载均衡分配到 B。
- B 虽然可以收到浏览器携带的 JSESSIONID，但本地可能没有对应的 Session。

因此，传统本地 Session 不适合直接用于多实例部署。

解决思路：将 Session 数据集中存储到 Redis，让不同服务器访问同一份登录状态。

### 3. Redis Token 登录机制

黑马点评采用 Redis Token 方案：

1. 用户登录成功。
2. 后端生成一个随机 Token。
3. 将用户信息保存到 Redis，以 Token 作为 Key 的一部分。
4. 将 Token 返回给前端。
5. 前端保存 Token。
6. 后续请求通过 HTTP 请求头携带 Token。
7. 后端通过 Token 查询 Redis，获取当前用户信息。

示意：

```text
Redis:

login:token_abc123 -> UserDTO
login:token_def456 -> UserDTO
```

与 JWT 不同，这里的 Token 通常是随机字符串，本身不包含用户信息，用户信息保存在 Redis 中。

---

## 二、JWT 与 Redis Token 的区别

### 1. JWT

JWT 主要由三部分组成：

- Header
- Payload
- Signature

服务器通过签名验证 Token 的完整性，并解析其中的用户声明。

多台服务器只要持有相同的签名密钥，或者相应的公钥，就可以独立验证 JWT。

基础验证过程不需要访问 Redis。

### 2. Redis Token

Redis Token 是随机生成的登录凭证。

服务器收到 Token 后：

1. 获取请求头中的 Token。
2. 根据 Token 拼接 Redis Key。
3. 查询 Redis。
4. 获取用户信息。
5. 识别当前请求的用户。

### 3. 方案对比

| 对比 | JWT | Redis Token |
|---|---|---|
| 用户信息 | 通常放在 Token 声明中 | 保存在 Redis |
| 身份验证 | 验证签名 | 查询 Redis |
| 多服务器支持 | 独立验签 | 共享 Redis |
| 即时注销 | 需要额外撤销机制 | 删除 Redis Key |
| 请求时 Redis 查询 | 基础验证不需要 | 通常需要 |
| 登录状态管理 | 相对无状态 | 集中式管理 |

注意：JWT 并不天然比 Redis Token 更安全，两者的安全性取决于密钥管理、Token 存储、传输保护和有效期等设计。

---

## 三、黑马点评双拦截器设计

### 1. 为什么需要两个拦截器？

项目需要解决两个不同的问题：

1. 如何识别当前请求对应的用户，并维护登录状态？
2. 当前业务接口是否要求用户必须登录？

因此将职责拆分为两个拦截器。

### 2. RefreshTokenInterceptor（Order = 0）

职责：全局识别用户、刷新登录状态。

拦截所有请求，包括公开接口。

执行流程：

1. 获取请求头中的 Token。
2. 根据 Token 查询 Redis。
3. 如果 Token 不存在，直接放行。
4. 如果 Redis 中存在用户信息：
   - 反序列化为 UserDTO。
   - 刷新 Redis Key 的 TTL。
   - 将用户信息保存到 UserHolder（ThreadLocal）。
5. 放行请求。

注意：

- 不负责判断接口是否需要登录。
- 不负责拦截未登录用户。
- 即使 Token 无效，也允许请求继续进入后续处理。

这样即使用户访问公开接口，也能刷新自己的登录状态。

### 3. LoginInterceptor（Order = 1）

职责：检查当前请求是否需要登录，以及用户是否已经登录。

执行流程：

1. 只拦截需要登录的接口。
2. 从 UserHolder 获取当前用户。
3. 如果用户不存在，返回未登录错误。
4. 如果用户存在，放行请求。

注意：

- 不重复查询 Redis。
- 不重复刷新 TTL。
- 只负责检查 ThreadLocal 中是否存在当前用户。

### 4. 双拦截器执行流程

```text
                  用户请求
                     |
                     v
       RefreshTokenInterceptor (Order=0)
                     |
              获取请求 Token
                     |
                查询 Redis
                /        \
             存在          不存在
              |              |
          获取用户信息       不设置用户
              |              |
          刷新 TTL            |
              |              |
       保存到 ThreadLocal     |
              \              /
               \            /
                     |
                  放行
                     |
                     v
          LoginInterceptor (Order=1)
                     |
              当前接口需要登录？
                 /       \
               否         是
               |          |
             放行      检查 UserHolder
                          |
                     /         \
                   有用户       无用户
                    |            |
                   放行         拦截
                    |            |
                    v            v
                Controller    返回未登录
```

---

## 四、ThreadLocal 的作用

### 1. 为什么需要 UserHolder？

RefreshTokenInterceptor 从 Redis 获取用户信息后，需要将用户信息传递给后续的 LoginInterceptor 和 Controller。

可以使用 ThreadLocal 保存当前线程对应的用户信息。

例如：

```java
public class UserHolder {

    private static final ThreadLocal<UserDTO> tl =
        new ThreadLocal<>();

    public static void saveUser(UserDTO user) {
        tl.set(user);
    }

    public static UserDTO getUser() {
        return tl.get();
    }

    public static void removeUser() {
        tl.remove();
    }
}
```

### 2. 为什么不直接在 Controller 中查询 Redis？

通过第一个拦截器统一完成用户识别，后续业务代码可以直接从 UserHolder 获取当前用户。

这样可以：

- 减少重复的身份查询代码。
- 统一处理登录状态。
- 将认证逻辑与业务逻辑分离。
- 让 Controller 更专注于业务处理。

### 3. 为什么必须清理 ThreadLocal？

Tomcat 会复用工作线程。

假设：

1. 请求 A 使用线程 T1。
2. 用户 A 的信息被保存到 ThreadLocal。
3. 请求 A 结束。
4. 线程 T1 被复用，处理用户 B 的请求。

如果不清理 ThreadLocal，可能造成用户信息残留和串号问题。

因此需要在拦截器的请求完成回调中执行：

```java
UserHolder.removeUser();
```

通常放在 `afterCompletion()` 中。

---

## 五、TTL 与登录状态续期

### 1. TTL 是什么？

TTL（Time To Live）表示 Redis Key 的剩余生存时间。

Redis 登录状态通常设置过期时间，例如 30 分钟。

### 2. 为什么需要刷新 TTL？

假设用户持续使用系统：

- 用户登录后获得 Token。
- Redis 设置过期时间。
- 用户不断访问系统。
- 每次请求经过 RefreshTokenInterceptor。
- 如果 Token 有效，就刷新 TTL。

这样可以实现类似滑动过期的效果。

### 3. Token 过期后的行为

假设用户长时间没有操作：

1. Redis Key 到期。
2. 用户再次发起请求。
3. RefreshTokenInterceptor 查询 Redis。
4. 查询不到用户信息，不设置 ThreadLocal。
5. 如果访问公开接口，仍然允许访问。
6. 如果访问受保护接口，LoginInterceptor 发现没有用户，返回未登录错误。
7. 用户需要重新登录。

注意：失效的是 Redis 中的 Token 对应 Key，而不是 MySQL 中的用户记录。

---

## 六、双拦截器的核心设计思想

两个拦截器分别解决不同的问题：

| 拦截器 | 核心职责 | 关键问题 |
|---|---|---|
| RefreshTokenInterceptor | 身份识别、刷新 TTL | 当前请求对应哪个用户？ |
| LoginInterceptor | 登录访问控制 | 当前接口是否允许匿名访问？ |

核心思想：

**身份识别与访问控制分离。**

第一个拦截器负责识别用户，不负责拒绝未登录请求。

第二个拦截器根据业务接口的要求，决定是否允许当前请求继续执行。

---

## 七、面试复习问题

1. Session 和 Cookie 有什么区别？
2. 为什么传统 Session 不适合直接用于多服务器部署？
3. Redis Token 如何实现多服务器共享登录状态？
4. JWT 和 Redis Token 有什么区别？
5. 为什么黑马点评使用两个拦截器？
6. 为什么 RefreshTokenInterceptor 需要拦截所有请求？
7. 为什么第一个拦截器不直接拦截未登录用户？
8. 第二个拦截器为什么不需要再次查询 Redis？
9. ThreadLocal 在当前项目中解决什么问题？
10. 为什么必须在请求结束后清理 ThreadLocal？
11. Redis TTL 刷新实现了什么效果？
12. 用户 Token 过期后，访问公开接口和受保护接口分别会发生什么？

---

## 八、本阶段总结

通过黑马点评登录模块，理解了从传统 Session 到 Redis Token 的演进过程。

掌握的主要技术：

- Redis 保存用户登录状态。
- Token 作为客户端登录凭证。
- Redis TTL 实现登录状态有效期管理。
- Spring MVC 拦截器实现统一认证。
- 双拦截器分离身份识别与访问控制。
- ThreadLocal 保存当前请求的用户上下文。

这套设计适用于许多前后端分离的 Java Web 业务系统。

后续重点转向 Redis 缓存设计、缓存异常处理、并发控制和秒杀业务。