package com.xiangli.config;

import com.xiangli.infrastructure.amap.AmapProperties;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.InitializingBean;
import org.springframework.core.env.Environment;
import org.springframework.core.env.Profiles;
import org.springframework.stereotype.Component;

/**
 * 生产环境启动校验（只校验「配错了会很危险」的项，不做业务校验）。
 * <p>
 * 目前只有一条：{@code xiangli.amap.sync-token}。
 * <p>
 * 为什么必须校验：{@code POST /shop/sync} 会触发高德全量同步——清旧数据、拉取、下载图片。
 * 这个接口在 {@code /shop/**} 的免登录白名单里，而 token 留空表示「不校验」，
 * 也就是任何人都能调用、烧配额、把库里的店铺数据洗掉。
 * <p>
 * 非 prod 保持现状（空 token 可用），否则本地演示和测试都得先配一个 token。
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class ProdGuard implements InitializingBean {

    /** sync-token 的最小长度：太短的 token 等于没有 */
    private static final int MIN_SYNC_TOKEN_LENGTH = 16;

    private final Environment environment;
    private final AmapProperties amapProperties;

    @Override
    public void afterPropertiesSet() {
        if (!environment.acceptsProfiles(Profiles.of("prod"))) {
            return;
        }

        String token = amapProperties.getSyncToken();
        if (token == null || token.trim().length() < MIN_SYNC_TOKEN_LENGTH) {
            throw new IllegalStateException(
                    "生产环境必须配置 XIANGLI_SYNC_TOKEN（至少 " + MIN_SYNC_TOKEN_LENGTH + " 位）："
                            + "POST /shop/sync 会触发高德全量同步且处于免登录白名单，"
                            + "token 留空等于任何人都能调用。当前值为空或过短。");
        }

        log.info("生产配置校验通过：sync-token 已配置（长度 {}）", token.length());
    }
}
