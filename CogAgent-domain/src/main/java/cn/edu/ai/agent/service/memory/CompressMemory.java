package cn.edu.ai.agent.service.memory;

import cn.edu.ai.infrastructure.cache.RedisCacheService;
import cn.edu.ai.infrastructure.vectordb.MilvusService;
import io.milvus.grpc.SearchResults;
import io.milvus.response.SearchResultsWrapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.ai.openai.OpenAiChatModel;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.*;

/**
 * 压缩记忆只在当前会话内生效。将较早的问答写成摘要，后续按问题从 Milvus 检索。
 */
@Slf4j
@Component
public class CompressMemory {

    // 沿用旧版 Redis 键，升级后仍可找到已有会话的摘要。
    private static final String ARCHIVE_HASH_KEY_PREFIX = "memory:long:archive-hash:";
    private static final String SUMMARY_KEY_PREFIX = "memory:long:summary:";

    private final MilvusService milvusService;
    private final RedisCacheService redisCacheService;
    private final OpenAiChatModel chatModel;
    private final EmbeddingModel embeddingModel;

    public CompressMemory(
            MilvusService milvusService,
            RedisCacheService redisCacheService,
            @Qualifier("fallbackChatModel") OpenAiChatModel chatModel,
            @Qualifier("qwenEmbeddingModel") EmbeddingModel embeddingModel
    ){
        this.milvusService = milvusService;
        this.redisCacheService = redisCacheService;
        this.chatModel = chatModel;
        this.embeddingModel = embeddingModel;
    }

    /**
     * 压缩记忆归档
     *
     * @param conversationId 会话 ID
     * @param history        会话历史
     */
    public void archive(String conversationId, List<String> history) {
        // 用 sha-256的key 判断之前是否写入
        String historyHash = sha256(String.join("\n", history));
        String hashKey = ARCHIVE_HASH_KEY_PREFIX + conversationId;
        String lastHash = redisCacheService.get(hashKey, String.class).orElse("");
        if (historyHash.equals(lastHash)) {
            return;
        }

        // 生成摘要
        String summary = generateSummary(history);
        if (summary == null || summary.isBlank()) throw new IllegalStateException("摘要为空");

        // 向量化写入 Milvus
        String memoryId = "memory-" + UUID.randomUUID().toString().replace("-", "");
        float[] vector = embeddingModel.embed(summary);
        if (vector == null || vector.length == 0) {
            throw new IllegalStateException("压缩记忆向量化结果为空");
        }
        long inserted = milvusService.insertMemoryVectors(List.of(memoryId), List.of(conversationId),
                List.of("conversation-summary"), List.of(toFloatList(vector)), List.of(summary));
        if (inserted != 1) throw new IllegalStateException("Milvus 未确认写入摘要");
        // Redis 长期保存sha-256的key。最近的摘要缓存 30 天，历史摘要始终从 Milvus 检索。
        redisCacheService.setPersistent(hashKey, historyHash);
        redisCacheService.set(SUMMARY_KEY_PREFIX + conversationId, summary, Duration.ofDays(30));
        log.info("压缩记忆归档成功: conversationId={}", conversationId);
    }

    /**
     * 将对话摘要存入压缩记忆
     *
     * @param conversationId 会话 ID
     * @param summary        摘要文本
     * @param embedding      摘要的向量表示
     */
    public void store(String conversationId, String summary, List<Float> embedding) {
        if (summary == null || summary.isBlank() || embedding == null || embedding.isEmpty()) return;

        String memoryId = "memory-" + UUID.randomUUID().toString().replace("-", "");
        milvusService.insertMemoryVectors(List.of(memoryId), List.of(conversationId),
                List.of("conversation-summary"), List.of(embedding), List.of(summary));

        redisCacheService.set(
            SUMMARY_KEY_PREFIX + conversationId,
                Map.of("summary", summary, "conversationId", conversationId),
                Duration.ofDays(30)
        );

        log.info("压缩记忆存储成功: conversationId={}", conversationId);
    }

    /** 有压缩记录就可以进行压缩记忆的检索 */
    public boolean hasArchive(String conversationId) {
        return redisCacheService.exists(ARCHIVE_HASH_KEY_PREFIX + conversationId)
                || redisCacheService.exists(SUMMARY_KEY_PREFIX + conversationId);
    }

    /**
     * 根据查询内容检索相关的压缩记忆
     *
     * @param queryEmbedding 查询向量
     * @param topK           返回数量
     * @param conversationId 会话 ID
     * @return 搜索结果
     */
    public SearchResults recall(List<Float> queryEmbedding, int topK, String conversationId) {
        log.debug("检索压缩记忆: conversationId={}, topK={}", conversationId, topK);
        return milvusService.searchMemorySimilar(queryEmbedding, topK, conversationId);
    }

    /**
     * 根据查询内容召回相关的压缩记忆
     *
     * @param conversationId 会话 ID
     * @param query          查询文本
     * @param topK           返回数量
     * @return 召回的压缩记忆内容列表
     */
    public List<String> recallByQuery(String conversationId, String query, int topK) {
        if (conversationId == null || conversationId.isBlank() || query == null || query.isBlank()) {
            return List.of();
        }

        float[] values = embeddingModel.embed(query);
        List<Float> vector = new ArrayList<>(values.length);
        for (float value : values) {
            vector.add(value);
        }

        return parseContents(recall(vector, topK, conversationId));
    }

    /**
     * 解析 Milvus 搜索结果，提取 content 字段
     */
    private List<String> parseContents(SearchResults raw) {
        if (raw == null || raw.getResults() == null) return List.of();

        SearchResultsWrapper wrapper = new SearchResultsWrapper(raw.getResults());
        List<String> contents = new ArrayList<>();
        if (wrapper.getRowRecords(0) == null || wrapper.getRowRecords(0).isEmpty()) return contents;

        for (int i = 0; i < wrapper.getRowRecords(0).size(); i++) {
            Map<String, Object> fields = wrapper.getRowRecords(0).get(i).getFieldValues();
            Object content = fields.get("content");
            if (content != null && !content.toString().isBlank()) {
                contents.add(content.toString());
            }
        }
        return contents;
    }

    /**
     * 生成对话摘要（通过 LLM 提取关键信息）
     *
     * @param conversationHistory 对话历史
     * @return 摘要文本
     */
    public String generateSummary(List<String> conversationHistory) {
        String historyText = String.join("\n", conversationHistory);

        String promptText = String.format("""
                请将以下对话历史总结为简短的摘要，保留任务目标、已确认的结论、约束和待办事项：
                
                对话历史：
                %s
                
                请输出摘要（不超过200字）：
                """, historyText);

        try{
            String summary = chatModel.call(new Prompt(promptText))
                    .getResult()
                    .getOutput()
                    .getText();
            log.info("生成对话摘要成功，长度: {}", summary.length());
            return summary;
        } catch (Exception e) {
            log.error("生成对话摘要失败", e);
            throw new IllegalStateException("对话摘要生成失败", e);
        }

    }

    /**
     * 计算文本的 SHA-256 哈希值，并以十六进制字符串的形式返回
     */
    private String sha256(String text) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(text.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception e) {
            throw new IllegalStateException("对话历史转化失败", e);
        }
    }

    private List<Float> toFloatList(float[] vector) {
        List<Float> values = new ArrayList<>(vector.length);
        for (float value : vector) {
            values.add(value);
        }
        return values;
    }
}
