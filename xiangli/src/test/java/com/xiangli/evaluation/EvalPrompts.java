package com.xiangli.evaluation;

import cn.hutool.core.util.StrUtil;
import com.xiangli.modules.shop.entity.Shop;

import java.util.List;

/** 候选模型回答与裁判评分的提示词（独立于生产 prompt，便于复现与调参）。 */
public final class EvalPrompts {

    private EvalPrompts() {
    }

    public static String candidateSystem() {
        return """
                你是「巷里」本地生活平台的探店助手，语气轻松简洁。
                规则：
                1. 优先依据【参考资料】回答，资料中没有的信息不要编造，直接说明没查到；
                2. 提到店铺时写出店名；不要自己编造链接；
                3. 回答控制在 120 字以内，能分点就分点。""";
    }

    public static String candidateUser(String query, List<Shop> shops) {
        return "【用户问题】\n" + query + "\n\n【参考资料】\n" + references(shops);
    }

    public static String judgeSystem() {
        return """
                你是严格的评估裁判。只输出 JSON，不要 Markdown 代码块，不要解释。
                字段：faithfulness(1-5 整数)、relevance(1-5 整数)、reason(不超过 200 字的中文短句)。
                评分标准：
                - faithfulness 忠实度：回答中的事实是否都能在【检索资料】中找到依据；5=全部有依据，1=大量编造或无依据；
                - relevance 相关性：回答是否切题并覆盖【参考答案】的要点；5=完全切题准确，1=离题或答非所问；
                - reason：一句话说明扣分原因；没有扣分写「无明显问题」。""";
    }

    public static String judgeUser(EvalCase evalCase, List<Shop> shops, String candidateAnswer) {
        return "【用户问题】\n" + evalCase.query()
                + "\n\n【检索资料】\n" + references(shops)
                + "\n\n【参考答案】\n" + evalCase.referenceAnswer()
                + "\n\n【模型回答】\n" + candidateAnswer;
    }

    /** 把检索到的 Shop 列表拼成裁判/候选模型能读的参考资料；空列表明确写「无检索结果」 */
    public static String references(List<Shop> shops) {
        if (shops == null || shops.isEmpty()) {
            return "（无检索结果）";
        }
        StringBuilder sb = new StringBuilder();
        for (Shop shop : shops) {
            sb.append("- ").append(StrUtil.blankToDefault(shop.getName(), "未知店铺"))
                    .append("｜").append(StrUtil.blankToDefault(shop.getArea(), "商圈未知"))
                    .append("｜评分 ").append(shop.getScore() == null ? "未知" : String.format("%.1f", shop.getScore() / 10.0))
                    .append("｜人均 ").append(shop.getAvgPrice() == null ? "未知" : shop.getAvgPrice() + " 元")
                    .append("｜").append(shop.getComments() == null ? 0 : shop.getComments()).append(" 条评价")
                    .append("｜营业时间 ").append(StrUtil.blankToDefault(shop.getOpenHours(), "未知"))
                    .append("｜地址 ").append(StrUtil.blankToDefault(shop.getAddress(), "未知"))
                    .append("\n");
        }
        return sb.toString().trim();
    }
}
