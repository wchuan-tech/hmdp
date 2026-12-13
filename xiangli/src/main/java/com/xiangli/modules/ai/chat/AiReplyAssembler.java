package com.xiangli.modules.ai.chat;

import com.xiangli.modules.ai.dto.ChatLink;
import com.xiangli.modules.shop.entity.Shop;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;

/**
 * 回复组装：把真实店铺记录变成可点击链接与 sources。
 * <p>
 * 原则不变（见 docs 3.6）：**链接永远来自真实记录，不让模型拼**。
 */
@Component
public class AiReplyAssembler {

    /** 把工具/子任务触达的店铺并进链接列表（按 id 去重） */
    public void mergeLinks(List<ChatLink> links, List<Shop> shops) {
        for (Shop shop : shops) {
            ChatLink link = toLink(shop);
            if (links.stream().noneMatch(l -> l.id().equals(link.id()))) {
                links.add(link);
            }
        }
    }

    /** 参考来源 = 预检索结果 + 流程中查到的店铺，去重 */
    public List<String> collectSources(List<Shop> related, List<Shop> touched) {
        List<String> names = new ArrayList<>();
        for (Shop shop : related) {
            if (!names.contains(shop.getName())) {
                names.add(shop.getName());
            }
        }
        for (Shop shop : touched) {
            if (!names.contains(shop.getName())) {
                names.add(shop.getName());
            }
        }
        return names;
    }

    /** 店铺 -> 前端可跳转的链接（路由与 app.js 的 #/shop/{id} 保持一致） */
    public ChatLink toLink(Shop shop) {
        return new ChatLink("shop", shop.getId(), shop.getName(), "#/shop/" + shop.getId());
    }
}
