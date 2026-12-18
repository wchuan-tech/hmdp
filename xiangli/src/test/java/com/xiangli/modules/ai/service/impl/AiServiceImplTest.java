package com.xiangli.modules.ai.service.impl;

import com.xiangli.common.context.UserHolder;
import com.xiangli.modules.ai.AiProperties;
import com.xiangli.modules.ai.chat.AiChatOrchestrator;
import com.xiangli.modules.ai.chat.AiConversationSupport;
import com.xiangli.modules.ai.dto.ChatMessage;
import com.xiangli.modules.ai.dto.ChatReply;
import com.xiangli.modules.ai.draft.AiDraftService;
import com.xiangli.modules.ai.memory.AiChatMemory;
import com.xiangli.modules.ai.summary.AiSummaryService;
import com.xiangli.modules.user.dto.UserDTO;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class AiServiceImplTest {
    private final AiProperties properties = new AiProperties();
    private final AiChatOrchestrator orchestrator = mock(AiChatOrchestrator.class);
    private final AiConversationSupport conversation = mock(AiConversationSupport.class);
    private final AiServiceImpl service = new AiServiceImpl(properties, orchestrator, conversation,
            mock(AiDraftService.class), mock(AiSummaryService.class), mock(com.xiangli.modules.ai.multimodal.AiImageAttachmentService.class));

    @AfterEach void clearUser() { UserHolder.removeUser(); }

    @Test
    void scopesPersistentConversationByAuthenticatedUser() {
        UserDTO user = new UserDTO(); user.setId(7L); UserHolder.saveUser(user);
        when(orchestrator.chat(anyList(), any(), any(), eq("user-7-c1"), anyList()))
                .thenReturn(new ChatReply("ok", false, List.of(), List.of(), "SIMPLE", List.of()));

        service.chat(List.of(new ChatMessage("user", "hello")), null, null, "c1", List.of());

        verify(orchestrator).chat(anyList(), any(), any(), eq("user-7-c1"), anyList());
    }

    @Test
    void anonymousConversationDoesNotEnterServerMemory() {
        UserHolder.removeUser();
        when(orchestrator.chat(anyList(), any(), any(), isNull(), anyList()))
                .thenReturn(new ChatReply("ok", false, List.of(), List.of(), "SIMPLE", List.of()));

        service.chat(List.of(new ChatMessage("user", "hello")), null, null, "c1", List.of());

        verify(orchestrator).chat(anyList(), any(), any(), isNull(), anyList());
    }
}
