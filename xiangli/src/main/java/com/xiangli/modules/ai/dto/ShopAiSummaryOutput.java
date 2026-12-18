package com.xiangli.modules.ai.dto;

import java.util.List;

/** Structured model output for a shop review summary. */
public record ShopAiSummaryOutput(String summary, List<String> pros, List<String> cons) {
}
