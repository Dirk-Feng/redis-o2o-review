package com.hmdp.utils;

public class RedisConstants {
    public static final String LOGIN_CODE_KEY = "login:code:";
    public static final Long LOGIN_CODE_TTL = 1L;
    public static final String LOGIN_USER_KEY = "login:token:";
    public static final Long LOGIN_USER_TTL = 30L;

    public static final Long CACHE_NULL_TTL = 2L;

    public static final Long CACHE_SHOP_TTL = 30L;
    public static final String CACHE_SHOP_KEY = "cache:shop:";
    public static final String CACHE_SHOP_TYPE_LIST_KEY = "cache:shop:type:list";
    public static final Long CACHE_SHOP_TYPE_LIST_TTL = 30L;

    public static final String LOCK_SHOP_KEY = "lock:shop:";
    public static final Long LOCK_SHOP_TTL = 10L;

    public static final String SECKILL_STOCK_KEY = "seckill:stock:";
    public static final String BLOG_LIKED_KEY = "blog:liked:";
    // follows:{userId} 是该用户主动关注的目标用户 ID 集合
    public static final String FOLLOW_KEY = "follows:";
    // feed:{followerId} 是粉丝的 ZSet 收件箱，成员为笔记 ID，分数为原始创建时间的毫秒值
    public static final String FEED_KEY = "feed:";
    // shop:geo:{typeId} 保存该类型商户的 ID 和经纬度
    public static final String SHOP_GEO_KEY = "shop:geo:";
    public static final String USER_SIGN_KEY = "sign:";
}
