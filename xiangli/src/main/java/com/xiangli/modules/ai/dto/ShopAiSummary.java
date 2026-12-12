package com.xiangli.modules.ai.dto;

import java.util.List;

/**
 * 店铺评价的 AI 摘要。
 *
 * @param summary      一句话总结
 * @param pros         优点列表
 * @param cons         槽点列表
 * @param fallback     是否走了规则兜底
 * @param cached       是否直接命中 Redis 缓存
 * @param commentCount 参与总结的评价条数
 */
public record ShopAiSummary(String summary,
                            List<String> pros,
                            List<String> cons,
                            boolean fallback,
                            boolean cached,
                            int commentCount) {
}
