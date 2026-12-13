package com.xiangli.modules.ai.prompt;

import cn.hutool.core.util.StrUtil;
import com.xiangli.modules.ai.dto.BlogDraft;
import com.xiangli.modules.content.entity.BlogComments;
import com.xiangli.modules.shop.entity.Shop;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.stream.Collectors;

/**
 * 提示词工厂：所有 prompt 文本集中在这里。
 * <p>
 * 从 {@code AiServiceImpl} 原样搬出来，一个字都没改——prompt 一旦变，行为就不是重构了。
 */
@Component
public class AiPromptFactory {

    private static final String SYSTEM_DRAFT = """
            你是本地生活平台的探店编辑，擅长写短小、口语化的探店笔记。
            只输出 JSON，不要 Markdown 代码块，不要解释。格式：
            {"title":"不超过20字","content":"80到150字的中文正文"}""";

    private static final String SYSTEM_SUMMARY = """
            你是本地生活平台的评价分析助手。根据用户给出的店铺评价，总结这家店的优点和槽点。
            只输出 JSON，不要 Markdown 代码块，不要解释。格式：
            {"summary":"一句话总结，40字以内","pros":["优点1","优点2"],"cons":["槽点1"]}
            pros 和 cons 各最多 3 条，每条 20 字以内；没有槽点时 cons 返回空数组。
            只根据给出的评价归纳，不要编造没出现过的信息。""";

    private static final String SYSTEM_CHAT = """
            你是「巷里」本地生活平台的探店助手，语气轻松、简洁。
            你能帮用户找店、判断某家店适不适合自己、解释优惠券和探店笔记怎么用。
            要求：
            1. 如果上下文里有【数据检索结果】，必须优先依据它回答，并带上店名和评分；
               里面写着「没有查到」时，就如实说没查到，并建议换个区域或关键词；
            2. 没有检索结果时，只根据对话信息和常识回答，不确定就直说「这个我不太确定」；
            3. 不要编造营业时间、价格、库存、优惠券面额；
            4. 提到检索结果里的店铺时，请原样写出店名（前端会自动把店名变成可点击链接），
               不要自己编 URL 或链接格式；
            5. 回答控制在 120 字以内，能分点就分点。""";

    public String chatSystem() {
        return SYSTEM_CHAT;
    }

    public String draftSystem() {
        return SYSTEM_DRAFT;
    }

    public String summarySystem() {
        return SYSTEM_SUMMARY;
    }

    /**
     * 系统提示词 + 上下文。
     * <p>
     * 两种情况：用户正在看某家店（shopId），或者问了一个带区域/品类的问题（检索结果）。
     */
    public String buildChatSystem(Shop current, List<Shop> related, boolean searched, String fallbackNote) {
        StringBuilder sb = new StringBuilder(SYSTEM_CHAT);

        if (current != null) {
            sb.append("\n用户当前正在浏览这家店：").append(current.getName())
                    .append("（").append(StrUtil.blankToDefault(current.getArea(), "商圈未知"))
                    .append("，人均 ").append(current.getAvgPrice() == null ? "未知" : current.getAvgPrice() + " 元")
                    .append("，评分 ").append(score10(current))
                    .append("，营业时间 ").append(StrUtil.blankToDefault(current.getOpenHours(), "未知"))
                    .append("）");
            return sb.toString();
        }

        if (!searched) {
            return sb.toString();
        }

        if (related.isEmpty()) {
            sb.append("\n【数据检索结果】按用户问题里的区域/品类条件，库里没有匹配的店铺，")
                    .append("请如实说明没查到，并建议换个区域或关键词，不要编造店名。");
            return sb.toString();
        }

        if (fallbackNote != null) {
            sb.append("\n注意：").append(fallbackNote).append("。\n");
        }

        sb.append("\n【数据检索结果】从库里按评分排序查到以下店铺，请优先据此回答：\n");
        for (Shop shop : related) {
            sb.append("- ").append(shop.getName())
                    .append("｜").append(StrUtil.blankToDefault(shop.getArea(), "商圈未知"))
                    .append("｜评分 ").append(score10(shop))
                    .append("｜人均 ").append(shop.getAvgPrice() == null ? "未知" : shop.getAvgPrice() + " 元")
                    .append("｜").append(shop.getComments() == null ? 0 : shop.getComments()).append(" 条评价\n");
        }
        return sb.toString();
    }

    /** 库里 score 是 0~50 的整数，展示时换算成 5 分制 */
    public String score10(Shop shop) {
        return shop.getScore() == null ? "未知" : String.format("%.1f", shop.getScore() / 10.0);
    }

    public String buildDraftPrompt(Shop shop, String keywords, String style) {
        return """
                店铺名称：%s
                商圈：%s
                地址：%s
                人均：%s 元
                营业时间：%s
                评分：%s
                用户关键词：%s
                期望风格：%s
                """.formatted(
                StrUtil.blankToDefault(shop.getName(), "未知"),
                StrUtil.blankToDefault(shop.getArea(), "未知"),
                StrUtil.blankToDefault(shop.getAddress(), "未知"),
                shop.getAvgPrice() == null ? "未知" : shop.getAvgPrice().toString(),
                StrUtil.blankToDefault(shop.getOpenHours(), "未知"),
                shop.getScore() == null ? "未知" : String.format("%.1f", shop.getScore() / 10.0),
                StrUtil.blankToDefault(keywords, "无"),
                StrUtil.blankToDefault(style, "轻松"));
    }

    public String buildSummaryPrompt(Shop shop, List<BlogComments> comments, int maxChars) {
        String list = comments.stream()
                .map(c -> "- " + StrUtil.maxLength(StrUtil.blankToDefault(c.getContent(), ""), maxChars))
                .collect(Collectors.joining("\n"));
        return """
                店铺：%s（人均 %s 元）
                评价共 %d 条：
                %s
                """.formatted(
                StrUtil.blankToDefault(shop.getName(), "未知"),
                shop.getAvgPrice() == null ? "未知" : shop.getAvgPrice().toString(),
                comments.size(),
                list);
    }
}
