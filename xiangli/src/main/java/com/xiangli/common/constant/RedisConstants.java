package com.xiangli.common.constant;

import com.xiangli.modules.content.entity.Blog;
import com.xiangli.modules.shop.entity.Shop;

/**
 * 全局 Redis key 前缀与存活时间。
 * <p>
 * 秒杀相关的 key 已单独收敛到 {@link com.xiangli.modules.order.enums.SeckillKeyEnum}，这里只保留其余业务。
 */
public final class RedisConstants {

    private RedisConstants() {
    }

    /** 短信验证码：login:code:{phone} */
    public static final String LOGIN_CODE_KEY = "login:code:";
    public static final Long LOGIN_CODE_TTL = 2L;

    /** 登录态：login:token:{token}，存 Hash */
    public static final String LOGIN_USER_KEY = "login:token:";
    public static final Long LOGIN_USER_TTL = 36000L;

    /** 空值缓存的存活时间（分钟），用于缓存穿透防护 */
    public static final Long CACHE_NULL_TTL = 2L;

    /** 店铺缓存：cache:shop:{id} */
    public static final String CACHE_SHOP_KEY = "cache:shop:";
    public static final Long CACHE_SHOP_TTL = 30L;

    /** 店铺缓存重建互斥锁：lock:shop:{id} */
    public static final String LOCK_SHOP_KEY = "lock:shop:";
    public static final Long LOCK_SHOP_TTL = 10L;

    /** 笔记点赞集合：blog:liked:{blogId}，ZSet，score 为点赞时间戳 */
    public static final String BLOG_LIKED_KEY = "blog:liked:";

    /** 关注关系：follows:{userId}，Set，成员是被关注的用户 id */
    public static final String FOLLOW_KEY = "follows:";

    /** 收件箱（推模式）：feed:{userId}，ZSet，score 为笔记发布时间戳 */
    public static final String FEED_KEY = "feed:";

    /** 店铺地理坐标：shop:geo:{typeId} */
    public static final String SHOP_GEO_KEY = "shop:geo:";

    /** 用户签到：sign:{userId}:{yyyyMM}，Bitmap，第 n 位代表当月第 n 天 */
    public static final String USER_SIGN_KEY = "sign:";
}
