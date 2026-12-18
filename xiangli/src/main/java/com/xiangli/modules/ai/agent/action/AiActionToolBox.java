package com.xiangli.modules.ai.agent.action;

import cn.hutool.core.util.StrUtil;
import com.xiangli.modules.ai.agent.PlainTextToolResultConverter;
import com.xiangli.modules.shop.entity.Shop;
import com.xiangli.modules.shop.service.IShopService;
import lombok.RequiredArgsConstructor;
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

/**
 * 演示用写工具集合：默认不注册（{@code xiangli.ai.actions.sample-enabled=false}）。
 * 只写 Redis 演示数据，不写业务库；必须经过人工确认才会真正执行。
 */
@Component
@RequiredArgsConstructor
public class AiActionToolBox {

    public static final String FAVORITE_SHOP = "favoriteShop";
    public static final String USER_ID_KEY = "aiUserId";
    public static final String CONVERSATION_ID_KEY = "aiConversationId";
    private static final String FAVORITES_PREFIX = "xiangli:ai:demo:favorites:";

    private final IShopService shopService;
    private final StringRedisTemplate redis;

    @Tool(name = FAVORITE_SHOP,
            description = "收藏指定店铺（需要用户确认后才会真正写入；只写演示数据，不改业务库）",
            resultConverter = PlainTextToolResultConverter.class)
    public String favoriteShop(@ToolParam(description = "店铺 id，数字") Long shopId, ToolContext toolContext) {
        Long userId = userId(toolContext);
        if (userId == null) {
            return "请先登录后再收藏店铺。";
        }
        Shop shop = shopId == null ? null : shopService.getById(shopId);
        if (shop == null) {
            return "店铺不存在，未收藏。";
        }
        try {
            redis.opsForSet().add(FAVORITES_PREFIX + userId, String.valueOf(shopId));
            return "已收藏店铺：" + StrUtil.blankToDefault(shop.getName(), "店铺 " + shopId) + "（演示数据）";
        } catch (Exception e) {
            return "收藏失败，请稍后重试。";
        }
    }

    /** 该工具是否需要人工确认 */
    public boolean requiresConfirmation(String toolName) {
        return FAVORITE_SHOP.equals(toolName);
    }

    public static Long userId(ToolContext context) {
        if (context == null || context.getContext() == null) {
            return null;
        }
        Object value = context.getContext().get(USER_ID_KEY);
        return value instanceof Number number ? number.longValue() : null;
    }
}
