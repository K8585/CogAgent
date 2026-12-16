package cn.edu.ai.agent.service.memory;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.util.List;

/**
 * 记忆管理器
 * 统一管理短期记忆和长期记忆，负责：
 *   写入消息到短期记忆
 *   构建 LLM 所需的消息上下文
 *   触发长期记忆的归档
 *   记忆的生命周期管理
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class MemoryManager {

    private final ShortTermMemory shortTermMemory;
    private final CompressMemory compressMemory;

    @Value("${agent.memory.long-term.enabled:true}")
    private boolean longTermEnabled;
    @Value("${agent.memory.short-term.max-turns:20}")
    private int maxTurns;
    @Value("${agent.memory.long-term.top-k:3}")
    private int longTermTopK;

    /** 同步和流式请求都只在正常完成后写入完整问答。 */
    public void saveTurn(String conversationId, String query, String reply) {
        if (reply == null || reply.isBlank()) return;
        try {
            long count = shortTermMemory.addTurn(conversationId, query, reply, longTermEnabled);
            if (longTermEnabled && count >= maxTurns * 2L) {
                // 【batch -> longTermMemory.archive(conversationId, batch)】被编译成一个 Consumer<List<String>> 对象
                // 这个对象的 accept 方法就是 longTermMemory.archive(conversationId, batch)
                shortTermMemory.archiveBatch(conversationId, batch -> compressMemory.archive(conversationId, batch));
            }
        } catch (Exception e) {
            log.error("保存对话或归档失败: conversationId={}", conversationId, e);
        }
    }

    /**
     * 召回记忆上下文
     * 组装顺序：近期对话历史 + 长期记忆
     */
    public String recallMemoryContext(String conversationId, String query) {
        StringBuilder context = new StringBuilder();

        // 短期记忆召回：最近对话历史
        List<String> history = shortTermMemory.getRecentHistory(conversationId, maxTurns);
        if (!history.isEmpty()) {
            context.append("近期对话历史：\n");
            for (String entry : history) {
                int separator = entry.indexOf(":");
                if (separator <= 0) continue;
                String role = entry.substring(0, separator);
                String content = entry.substring(separator + 1);
                context.append("user".equals(role) ? "用户: " : "助手: ").append(content).append("\n");
            }
        }

        // 长期记忆召回：向量检索相关摘要
        if (longTermEnabled) {
            try {
                if (!compressMemory.hasArchive(conversationId)) return context.toString();
                List<String> memories = compressMemory.recallByQuery(conversationId, query, longTermTopK);
                if (!memories.isEmpty()) {
                    context.append("\n相关长期记忆：\n");
                    for (String memory : memories) {
                        context.append("- ").append(memory).append("\n");
                    }
                }
            } catch (Exception e) {
                log.warn("长期记忆召回失败: conversationId={}", conversationId, e);
            }
        }

        return context.toString();
    }

    /**
     * 清除短期记忆
     */
    public void clearMemory(String conversationId) {
        shortTermMemory.clear(conversationId);
    }

    /**
     * 获取会话的短期对话历史
     */
    public List<String> getHistory(String conversationId) {
        return shortTermMemory.getHistory(conversationId);
    }

}
