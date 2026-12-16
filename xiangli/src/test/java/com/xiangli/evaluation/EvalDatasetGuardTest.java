package com.xiangli.evaluation;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 数据集读取与成本保护（不调 LLM、不启 Spring）：
 * 默认只允许冒烟集；全量数据集必须显式 allow-full-dataset。
 */
class EvalDatasetGuardTest {

    @Test
    void reads_smoke_dataset_with_five_cases() {
        List<EvalCase> cases = new JsonlDatasetReader().read("classpath:eval/smoke-dataset.jsonl");
        assertEquals(5, cases.size());
        for (EvalCase c : cases) {
            assertTrue(c.id() != null && !c.id().isBlank());
            assertTrue(c.query() != null && !c.query().isBlank());
            assertTrue(c.expectedDocIds() != null && !c.expectedDocIds().isEmpty());
            assertTrue(c.referenceAnswer() != null && !c.referenceAnswer().isBlank());
        }
    }

    @Test
    void reads_full_dataset_with_twelve_cases() {
        List<EvalCase> cases = new JsonlDatasetReader().read("classpath:eval/dataset.jsonl");
        assertEquals(12, cases.size());
    }

    @Test
    void full_dataset_is_blocked_without_explicit_confirmation() {
        EvalConfig config = new EvalConfig();
        config.setDataset("classpath:eval/dataset.jsonl");
        config.setAllowFullDataset(false);

        ModelEvaluationRunner runner = new ModelEvaluationRunner(config, null, null);
        IllegalStateException ex = assertThrows(IllegalStateException.class, runner::run);
        assertTrue(ex.getMessage().contains("allow-full-dataset"),
                "拒绝全量时应提示如何显式确认，实际: " + ex.getMessage());
    }
}
