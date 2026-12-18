package com.xiangli.modules.ai.agent;

import com.xiangli.modules.ai.AiProperties;
import lombok.extern.slf4j.Slf4j;

import java.util.Map;

/**
 * 模型能力矩阵（按 DeepSeek 当前文档 + 实测核对，日期 2026-12-18）。
 * <p>
 * 预设：
 * <ul>
 *   <li>{@code deepseek-chat}：legacy 别名，文档称 2026-07-24 退役；实测当前仍路由到 deepseek-flash 非思考模式；</li>
 *   <li>{@code deepseek-reasoner}：legacy 别名，实测路由到 thinking 模式；当前文档要求带 tools 时回传历史
 *       reasoning_content，而 Spring AI 1.1.8 不回传，因此预设 {@code supportsTools=false}（走 Agent 直接降级）；</li>
 *   <li>{@code deepseek-flash} / {@code deepseek-v4-pro}：当前模型，1,048,576 上下文 / 393,216 最大输出，
 *       支持 tools 与 json_object；思考模式默认开启，工具调用时会按配置通过 extraBody 关闭思考；</li>
 * </ul>
 * 所有值都可以通过 {@code xiangli.ai.capabilities.presets.*} 或全局覆盖字段在 yaml 中改写。
 */
@Slf4j
public record ModelCapabilities(boolean supportsTools,
                                boolean supportsJsonOutput,
                                boolean supportsReasoning,
                                int maxContextTokens,
                                int maxOutputTokens) {

    /** 内置预设（字段缺失时回落；yaml 可覆盖） */
    private static final Map<String, ModelCapabilities> PRESETS = Map.of(
            "deepseek-chat", new ModelCapabilities(true, true, false, 1_048_576, 393_216),
            "deepseek-reasoner", new ModelCapabilities(false, true, true, 1_048_576, 393_216),
            "deepseek-flash", new ModelCapabilities(true, true, true, 1_048_576, 393_216),
            "deepseek-v4-pro", new ModelCapabilities(true, true, true, 1_048_576, 393_216)
    );

    /** 未知模型的安全默认：保持旧的 OpenAI 兼容行为，不假设支持思考模式 */
    private static final ModelCapabilities UNKNOWN = new ModelCapabilities(true, true, false, 0, 0);

    public static ModelCapabilities resolve(AiProperties properties) {
        return resolve(properties, properties.getModel());
    }

    public static ModelCapabilities resolve(AiProperties properties, String model) {
        ModelCapabilities base = model == null ? null : PRESETS.get(model);
        if (base == null) {
            base = UNKNOWN;
            log.warn("模型 {} 没有能力预设，按通用 OpenAI 兼容模型（supportsTools=true, reasoning=false）处理；"
                    + "请在 xiangli.ai.capabilities.presets 中显式配置", model);
        }
        AiProperties.Capabilities cfg = properties.getCapabilities();
        AiProperties.Capabilities.Preset preset = model == null ? null : cfg.getPresets().get(model);

        boolean tools = coalesce(cfg.getSupportsTools(),
                preset == null ? null : preset.getSupportsTools(), base.supportsTools());
        boolean json = coalesce(cfg.getSupportsJsonOutput(),
                preset == null ? null : preset.getSupportsJsonOutput(), base.supportsJsonOutput());
        boolean reasoning = coalesce(cfg.getSupportsReasoning(),
                preset == null ? null : preset.getSupportsReasoning(), base.supportsReasoning());
        int context = coalesce(cfg.getMaxContextTokens(),
                preset == null ? null : preset.getMaxContextTokens(), base.maxContextTokens());
        int output = coalesce(cfg.getMaxOutputTokens(),
                preset == null ? null : preset.getMaxOutputTokens(), base.maxOutputTokens());
        return new ModelCapabilities(tools, json, reasoning, context, output);
    }

    /** 全局覆盖 > 模型 preset > 内置预设 */
    private static boolean coalesce(Boolean global, Boolean preset, boolean fallback) {
        if (global != null) {
            return global;
        }
        return preset != null ? preset : fallback;
    }

    private static int coalesce(Integer global, Integer preset, int fallback) {
        if (global != null) {
            return Math.max(0, global);
        }
        return preset != null ? Math.max(0, preset) : fallback;
    }
}
