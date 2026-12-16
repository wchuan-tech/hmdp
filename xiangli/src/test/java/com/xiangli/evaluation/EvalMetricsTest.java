package com.xiangli.evaluation;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** 检索层确定性指标的纯单测（不调 LLM）。 */
class EvalMetricsTest {

    @Test
    void recall_at_k_counts_hits_in_top_k() {
        List<String> retrieved = List.of("shop-9", "shop-12", "shop-7");
        List<String> expected = List.of("shop-12", "shop-9");

        assertEquals(1.0, EvalMetrics.recallAtK(retrieved, expected, 5), 1e-9);
        assertEquals(1.0, EvalMetrics.recallAtK(retrieved, expected, 2), 1e-9);
        // K=1 只看到 shop-9，命中 1/2
        assertEquals(0.5, EvalMetrics.recallAtK(retrieved, expected, 1), 1e-9);
    }

    @Test
    void doc_ids_are_normalized_and_deduped() {
        List<String> retrieved = List.of("9", "SHOP-12", "shop-9");
        List<String> expected = List.of("shop-9", "12", "shop-3");

        // 去重后前 2 个实际是 shop-9、shop-12；命中 2/3
        assertEquals(2.0 / 3.0, EvalMetrics.recallAtK(retrieved, expected, 5), 1e-9);
    }

    @Test
    void mrr_uses_first_relevant_rank() {
        assertEquals(1.0, EvalMetrics.reciprocalRank(
                List.of("shop-9", "shop-12"), List.of("shop-9"), 5), 1e-9);
        assertEquals(0.5, EvalMetrics.reciprocalRank(
                List.of("shop-1", "shop-12", "shop-9"), List.of("shop-12"), 5), 1e-9);
        assertEquals(0.0, EvalMetrics.reciprocalRank(
                List.of("shop-1", "shop-2"), List.of("shop-3"), 5), 1e-9);
        // K=1 时看不到第 2 位的 shop-12
        assertEquals(0.0, EvalMetrics.reciprocalRank(
                List.of("shop-1", "shop-12"), List.of("shop-12"), 1), 1e-9);
    }

    @Test
    void empty_expected_list_gives_zero() {
        assertEquals(0.0, EvalMetrics.recallAtK(List.of("shop-1"), List.of(), 5), 1e-9);
        assertEquals(0.0, EvalMetrics.reciprocalRank(List.of("shop-1"), List.of(), 5), 1e-9);
    }
}
