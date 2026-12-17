package cn.edu.ai.agent.service.memory;

import cn.edu.ai.infrastructure.cache.RedisCacheService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * 短期记忆，按会话保存最近的问答。Redis 列表中，一轮对应两条消息，先用户、后助手。
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class ShortTermMemory {

    private final RedisCacheService cacheService;

    private final CompressMemory compressMemory;

    @Value("${agent.memory.short-term.max-turns:20}")
    private int maxTurns;
    @Value("${agent.memory.short-term.ttl-minutes:60}")
    private int ttlMinutes;

    private static final String KEY_PREFIX = "memory:short:";

    /** 开启压缩时先保留原文，等摘要写入成功再移除；关闭时直接保留最近 N 轮。 */
    public long addTurn(String conversationId, String query, String reply, boolean compressionEnabled) {
        return cacheService.appendTurn(KEY_PREFIX + conversationId, "user:" + query, "assistant:" + reply,
                Duration.ofMinutes(ttlMinutes), compressionEnabled ? 0 : maxTurns * 2);
    }

    /** 默认满 20 轮时只压缩最早 10 轮，保留最近 10 轮供用户继续追问。 */
    public void compressOldestTurns(String conversationId) {
        String key = KEY_PREFIX + conversationId;
        String lock = "memory:archive-lock:" + conversationId;
        String token = UUID.randomUUID().toString();
        // 同一会话可能同时完成多次请求，只让一个请求生成摘要。
        if (!cacheService.tryLock(lock, token, Duration.ofMinutes(5))) {
            return;
        }
        try {
            // 拿到锁后重新检查，前一个请求可能已经压缩过了。
            int windowSize = maxTurns * 2;
            List<String> window = cacheService.listRange(key, 0, windowSize - 1);
            if (window == null || window.size() < windowSize) {
                return;
            }
            // 要压缩的对话回合数（一轮对话两条信息）
            int turnsToCompress = Math.max(1, maxTurns / 2);
            // 要压缩的最早的信息
            List<String> oldestMessages = window.subList(0, turnsToCompress * 2);
            compressMemory.archive(conversationId, oldestMessages);

            // 生成摘要期间可能有新消息入队，只移除刚才压缩的那段原文。
            cacheService.removePrefix(key, oldestMessages);
        } finally {
            cacheService.unlock(lock, token);
        }
    }

    /**
     * 获取 Redis 中尚未压缩的原文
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
