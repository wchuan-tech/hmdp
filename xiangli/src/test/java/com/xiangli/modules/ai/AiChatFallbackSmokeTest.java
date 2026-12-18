package com.xiangli.modules.ai;

import com.xiangli.infrastructure.mq.VoucherOrderConsumer;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 无 Key 环境的冒烟测试：
 * 应用能正常启动（不因为缺 Key 失败），/ai/chat 返回 fallback=true 的演示文案。
 * <p>
 * 测试 profile 里把 {@code xiangli.ai.enabled} 设为 false，避免误用本机环境变量里的真实 Key。
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class AiChatFallbackSmokeTest {

    // 启动对话接口测试时，避免后台消费者读取本地订单流。
    @MockitoBean
    private VoucherOrderConsumer voucherOrderConsumer;

    @Autowired
    private MockMvc mockMvc;

    @Test
    void historyLimitRejectsOversizedRequestsOnly() throws Exception {
        String item = "{\"role\":\"user\",\"content\":\"好\"}";
        for (int size : new int[]{60, 61}) {
            String body = "{\"messages\":[" + String.join(",", java.util.Collections.nCopies(size, item)) + "]}";
            mockMvc.perform(post("/ai/chat").contentType(MediaType.APPLICATION_JSON).content(body))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.success").value(size == 60));
        }
    }

    @Test
    @DisplayName("无 Key：/ai/chat 正常返回兜底文案")
    void chat_falls_back_without_key() throws Exception {
        mockMvc.perform(post("/ai/chat")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"messages\":[{\"role\":\"user\",\"content\":\"你好\"}]}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true))
                .andExpect(jsonPath("$.data.fallback").value(true))
                .andExpect(jsonPath("$.data.route").value("SIMPLE"))
                .andExpect(jsonPath("$.data.reply").isNotEmpty());
    }
}
