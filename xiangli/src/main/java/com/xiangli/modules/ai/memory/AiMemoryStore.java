package com.xiangli.modules.ai.memory;

import org.springframework.ai.chat.memory.ChatMemoryRepository;

/** Chat history and compaction state share a backend and lifecycle. */
public interface AiMemoryStore extends ChatMemoryRepository {
    void appendedTurn(String id, int previousSize);
    AiChatMemory.Progress progress(String id);
    void saveSummary(String id, AiChatMemory.Summary summary);
}
