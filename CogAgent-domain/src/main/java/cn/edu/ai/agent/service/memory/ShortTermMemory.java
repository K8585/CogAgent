package cn.edu.ai.agent.service.memory;

import cn.edu.ai.infrastructure.cache.RedisCacheService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

/**
 * 短期记忆
 * 基于 Redis List 存储近期对话历史，自动滑动窗口淘汰。
 * 适用于维持单次会话上下文。
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class ShortTermMemory {

    private final RedisCacheService cacheService;

    @Value("${agent.memory.short-term.max-turns:20}")
    private int maxTurns;
    @Value("${agent.memory.short-term.ttl-minutes:60}")
    private int ttlMinutes;

    private static final String KEY_PREFIX = "memory:short:";

    /** 归档开启时保留待处理的队首，成功归档后才裁剪。 */
    public long addTurn(String conversationId, String query, String reply, boolean archiveEnabled) {
        return cacheService.appendTurn(KEY_PREFIX + conversationId, "user:" + query, "assistant:" + reply,
                Duration.ofMinutes(ttlMinutes), archiveEnabled ? 0 : maxTurns * 2);
    }

    public void archiveBatch(String conversationId, java.util.function.Consumer<List<String>> archive) {
        String key = KEY_PREFIX + conversationId;
        String lock = "memory:archive-lock:" + conversationId;
        String token = java.util.UUID.randomUUID().toString();
        // 加锁
        if (!cacheService.tryLock(lock, token, Duration.ofMinutes(5))) {
            return;
        }
        try {
            // 从短期记忆取消息
            List<String> batch = cacheService.listRange(key, 0, maxTurns * 2L - 1);
            if (batch == null || batch.size() < maxTurns * 2) return;
            // 实际调用 longTermMemory.archive(conversationId, batch)
            archive.accept(batch);
            cacheService.removePrefix(key, batch);
        } finally {
            // 解锁
            cacheService.unlock(lock, token);
        }
    }

    /**
     * 获取会话的完整对话历史
     */
    public List<String> getHistory(String conversationId) {
        String key = KEY_PREFIX + conversationId;
        List<String> history = cacheService.listRange(key, 0, -1);
        return history != null ? history : new ArrayList<>();
    }

    /**
     * 获取最近 N 轮对话
     */
    public List<String> getRecentHistory(String conversationId, int turns) {
        String key = KEY_PREFIX + conversationId;
        List<String> history = cacheService.listRange(key, -turns * 2L, -1);
        return history != null ? history : new ArrayList<>();
    }

    /**
     * 清除会话的短期记忆
     */
    public void clear(String conversationId) {
        String key = KEY_PREFIX + conversationId;
        cacheService.delete(key);
        log.info("清除短期记忆: conversationId={}", conversationId);
    }
}
