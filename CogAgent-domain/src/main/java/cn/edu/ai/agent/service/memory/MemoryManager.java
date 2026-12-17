package cn.edu.ai.agent.service.memory;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.util.List;

/** 会话 ID 用来找同一会话内的短期记忆和压缩记忆，用户 ID 用来找跨对话偏好。 */
@Slf4j
@Service
@RequiredArgsConstructor
public class MemoryManager {

    private final ShortTermMemory shortTermMemory;
    private final CompressMemory compressMemory;
    private final LongTermMemory longTermMemory;

    @Value("${agent.memory.compression.enabled:true}")
    private boolean compressionEnabled;
    @Value("${agent.memory.short-term.max-turns:20}")
    private int maxTurns;
    @Value("${agent.memory.compression.top-k:3}")
    private int summaryTopK;

    /** 同步和流式请求都只在正常完成后写入完整问答。 */
    public void saveTurn(String userId, String conversationId, String query, String reply) {
        if (reply == null || reply.isBlank()) return;
        try {
            long count = shortTermMemory.addTurn(conversationId, query, reply, compressionEnabled);
            if (compressionEnabled && count >= maxTurns * 2L) {
                shortTermMemory.compressOldestTurns(conversationId);
            }
        } catch (Exception e) {
            log.error("保存对话或压缩失败: conversationId={}", conversationId, e);
        }

        // 用户可能只聊一轮就新建对话，记录偏好无需等待窗口填满。
        try {
            longTermMemory.remember(userId, query);
        } catch (Exception e) {
            log.warn("更新用户偏好失败，本轮回答仍正常返回", e);
        }
    }

    public String recallMemoryContext(String userId, String conversationId, String query) {
        StringBuilder context = new StringBuilder();

        // 新会话没有原文和摘要，也可以沿用同一用户的偏好。
        try {
            String profile = longTermMemory.recall(userId);
            if (!profile.isBlank()) {
                context.append("用户长期偏好（仅在相关时参考，当前请求优先）：\n");
                context.append(profile).append("\n");
            }
        } catch (Exception e) {
            log.warn("读取用户偏好失败，继续使用会话记忆", e);
        }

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

        // 只检索当前会话中与问题相关的旧摘要
        if (compressionEnabled) {
            try {
                if (!compressMemory.hasArchive(conversationId)) return context.toString();
                List<String> memories = compressMemory.recallByQuery(conversationId, query, summaryTopK);
                if (!memories.isEmpty()) {
                    context.append("\n本会话早期摘要：\n");
                    for (String memory : memories) {
                        context.append("- ").append(memory).append("\n");
                    }
                }
            } catch (Exception e) {
                log.warn("检索会话摘要失败: conversationId={}", conversationId, e);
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
