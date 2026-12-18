package com.xiangli.modules.ai.agent;

import com.xiangli.modules.ai.AiProperties;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 能力矩阵纯单测：内置预设、yaml 覆盖、未知模型安全默认。 */
class ModelCapabilitiesTest {

    @Test
    void builtin_presets_match_current_deepseek_docs() {
        AiProperties properties = new AiProperties();
        properties.setModel("deepseek-chat");
        ModelCapabilities chat = ModelCapabilities.resolve(properties);
        assertTrue(chat.supportsTools());
        assertTrue(chat.supportsJsonOutput());
        assertFalse(chat.supportsReasoning());
        assertEquals(1_048_576, chat.maxContextTokens());
        assertEquals(393_216, chat.maxOutputTokens());

        properties.setModel("deepseek-reasoner");
        ModelCapabilities reasoner = ModelCapabilities.resolve(properties);
        assertFalse(reasoner.supportsTools(), "当前适配器无法回传 reasoning_content，工具链路降级");
        assertTrue(reasoner.supportsJsonOutput());
        assertTrue(reasoner.supportsReasoning());

        properties.setModel("deepseek-flash");
        ModelCapabilities flash = ModelCapabilities.resolve(properties);
        assertTrue(flash.supportsTools());
        assertTrue(flash.supportsJsonOutput());
        assertTrue(flash.supportsReasoning());

        properties.setModel("deepseek-v4-pro");
        assertTrue(ModelCapabilities.resolve(properties).supportsTools());
    }

    @Test
    void yaml_preset_and_global_override_take_effect() {
        AiProperties properties = new AiProperties();
        properties.setModel("deepseek-chat");
        AiProperties.Capabilities.Preset preset = new AiProperties.Capabilities.Preset();
        preset.setSupportsTools(false);
        preset.setMaxContextTokens(8000);
        properties.getCapabilities().getPresets().put("deepseek-chat", preset);
        properties.getCapabilities().setSupportsReasoning(true);

        ModelCapabilities capabilities = ModelCapabilities.resolve(properties);

        assertFalse(capabilities.supportsTools());
        assertTrue(capabilities.supportsReasoning(), "全局覆盖优先于预设未覆盖字段");
        assertEquals(8000, capabilities.maxContextTokens());
        assertEquals(393_216, capabilities.maxOutputTokens(), "预设未覆盖字段继续使用内置值");
    }

    @Test
    void full_preset_is_still_overridden_by_global_switch() {
        AiProperties properties = new AiProperties();
        properties.setModel("deepseek-flash");
        AiProperties.Capabilities.Preset preset = new AiProperties.Capabilities.Preset();
        preset.setSupportsTools(true);
        preset.setSupportsReasoning(true);
        preset.setMaxContextTokens(1_048_576);
        preset.setMaxOutputTokens(393_216);
        properties.getCapabilities().getPresets().put("deepseek-flash", preset);
        properties.getCapabilities().setSupportsTools(false);
        properties.getCapabilities().setSupportsReasoning(false);

        ModelCapabilities capabilities = ModelCapabilities.resolve(properties);

        assertFalse(capabilities.supportsTools(), "全局覆盖必须优先于完整 preset");
        assertFalse(capabilities.supportsReasoning());
        assertEquals(1_048_576, capabilities.maxContextTokens());
    }

    @Test
    void unknown_model_uses_safe_openai_compatible_fallback() {
        AiProperties properties = new AiProperties();
        properties.setModel("custom-openai-compatible");

        ModelCapabilities capabilities = ModelCapabilities.resolve(properties);

        assertTrue(capabilities.supportsTools());
        assertTrue(capabilities.supportsJsonOutput());
        assertFalse(capabilities.supportsReasoning());
        assertEquals(0, capabilities.maxContextTokens());
        assertEquals(0, capabilities.maxOutputTokens());
    }
}
