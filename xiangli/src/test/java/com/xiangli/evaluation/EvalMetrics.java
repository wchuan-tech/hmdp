package com.xiangli.evaluation;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * 检索层确定性指标：Recall@K 与 MRR（纯代码计算，不调 LLM）。
 */
public final class EvalMetrics {

    private EvalMetrics() {
    }

    /** 把 "49" / "shop-49" / "SHOP-49" 统一成 "shop-49" */
    public static String canonicalDocId(String raw) {
        if (raw == null) {
            return "";
        }
        String id = raw.trim().toLowerCase(Locale.ROOT);
        if (id.isEmpty()) {
            return "";
        }
        return id.startsWith("shop-") ? id : "shop-" + id;
    }

    private static Set<String> expectedSet(List<String> expectedDocIds) {
        Set<String> set = new LinkedHashSet<>();
        if (expectedDocIds != null) {
            for (String id : expectedDocIds) {
                String canonical = canonicalDocId(id);
                if (!canonical.isEmpty()) {
                    set.add(canonical);
                }
            }
        }
        return set;
    }

    /**
     * Recall@K = 前 K 个检索结果中命中标准答案的文档数 / 标准答案文档总数。
     * 标准答案为空时返回 0（数据集校验会拒绝空列表）。
     */
    public static double recallAtK(List<String> retrievedDocIds, List<String> expectedDocIds, int k) {
        Set<String> expected = expectedSet(expectedDocIds);
        if (expected.isEmpty() || k <= 0) {
            return 0.0;
        }
        Set<String> hits = new LinkedHashSet<>();
        List<String> topK = topK(retrievedDocIds, k);
        for (String id : topK) {
            String canonical = canonicalDocId(id);
            if (expected.contains(canonical)) {
                hits.add(canonical);
            }
        }
        return hits.size() / (double) expected.size();
    }

    /** MRR 中单条用例的倒数排名：首个相关文档的 1/rank，没有命中为 0 */
    public static double reciprocalRank(List<String> retrievedDocIds, List<String> expectedDocIds, int k) {
        Set<String> expected = expectedSet(expectedDocIds);
        if (expected.isEmpty() || k <= 0) {
            return 0.0;
        }
        List<String> topK = topK(retrievedDocIds, k);
        for (int i = 0; i < topK.size(); i++) {
            if (expected.contains(canonicalDocId(topK.get(i)))) {
                return 1.0 / (i + 1);
            }
        }
        return 0.0;
    }

    private static List<String> topK(List<String> retrievedDocIds, int k) {
        List<String> top = new ArrayList<>();
        if (retrievedDocIds == null) {
            return top;
        }
        Set<String> seen = new LinkedHashSet<>();
        for (String id : retrievedDocIds) {
            String canonical = canonicalDocId(id);
            if (!canonical.isEmpty() && seen.add(canonical)) {
                top.add(canonical);
                if (top.size() >= k) {
                    break;
                }
            }
        }
        return top;
    }
}
