package cn.edu.ai.infrastructure.cache;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Redis 缓存服务
 * 提供类型安全的缓存操作，支持对象序列化/反序列化
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class RedisCacheService {

    private final StringRedisTemplate redisTemplate;
    private final ObjectMapper objectMapper;

    private static final String KEY_PREFIX = "agent:";

    /**
     * 写入缓存（带过期时间）
     */
    public <T> void set(String key, T value, Duration ttl) {
        try {
            String json = objectMapper.writeValueAsString(value);   // 把 Java 对象 转换成 JSON 字符串
            redisTemplate.opsForValue().set(buildKey(key), json, ttl);
            log.debug("写入缓存: key={}, ttl={}s", key, ttl.getSeconds());
        } catch (JsonProcessingException e) {
            log.error("缓存序列化失败: key={}", key, e);
        }
    }

    /**
     * 读取缓存
     */
    public <T> Optional<T> get(String key, Class<T> clazz) {
        String json = redisTemplate.opsForValue().get(buildKey(key));
        if (json == null) {
            return Optional.empty();
        }

        try {
            T value = objectMapper.readValue(json, clazz);
            log.debug("命中缓存: key={}", key);
            return Optional.of(value);
        } catch (JsonProcessingException e) {
            log.error("缓存反序列化失败: key={}", key, e);
            return Optional.empty();
        }
    }

    /**
     * 删除缓存
     */
    public void delete(String key) {
        redisTemplate.delete(buildKey(key));
        log.debug("删除缓存: key={}", key);
    }

    /**
     * 右侧追加到列表（用于消息历史）
     */
    public void listRightPush(String key, String value) {
        redisTemplate.opsForList().rightPush(buildKey(key), value);
    }

    /**
     * 获取列表范围
     */
    public List<String> listRange(String key, long start, long end) {
        return redisTemplate.opsForList().range(buildKey(key), start, end);
    }

    /**
     * 裁剪列表，只保留指定范围
     */
    public void listTrim(String key, long start, long end) {
        redisTemplate.opsForList().trim(buildKey(key), start, end);
    }

    /**
     * 设置过期时间
     */
    public void expire(String key, Duration ttl) {
        redisTemplate.expire(buildKey(key), ttl);
    }

    /**
     * 判断 key 是否存在
     */
    public boolean exists(String key) {
        return Boolean.TRUE.equals(redisTemplate.hasKey(buildKey(key)));
    }

    /** 同一轮的问答原子入队并续期: 往 Redis 的一个 list 里一次压入 question 和 answer，设置过期时间，超过上限就截断保留最新的。返回压入后列表的长度 */
    public long appendTurn(String key, String question, String answer, Duration ttl, int limit) {
        var script = new DefaultRedisScript<>("""
                local n = redis.call('RPUSH', KEYS[1], ARGV[1], ARGV[2])
                redis.call('EXPIRE', KEYS[1], ARGV[3])
                local limit = tonumber(ARGV[4])
                if limit > 0 then redis.call('LTRIM', KEYS[1], -limit, -1) end
                return n
                """, Long.class);
        return redisTemplate.execute(script, List.of(buildKey(key)), question, answer,
                Long.toString(ttl.toSeconds()), Integer.toString(limit));
    }

    /** Redis Hash 的各字段可以独立更新，避免读出整个对象再覆盖写回。 */
    public void putHashField(String key, String field, String value) {
        redisTemplate.opsForHash().put(buildKey(key), field, value);
    }

    public void removeHashField(String key, String field) {
        redisTemplate.opsForHash().delete(buildKey(key), field);
    }

    public Map<Object, Object> getHash(String key) {
        return redisTemplate.opsForHash().entries(buildKey(key));
    }

    public void setPersistent(String key, String value) {
        try {
            redisTemplate.opsForValue().set(buildKey(key), objectMapper.writeValueAsString(value));
        } catch (JsonProcessingException e) {
            throw new IllegalArgumentException("归档标记序列化失败", e);
        }
    }

    public boolean tryLock(String key, String token, Duration ttl) {
        return Boolean.TRUE.equals(redisTemplate.opsForValue().setIfAbsent(buildKey(key), token, ttl));
    }

    public void unlock(String key, String token) {
        redisTemplate.execute(new DefaultRedisScript<>("""
                if redis.call('GET', KEYS[1]) == ARGV[1] then return redis.call('DEL', KEYS[1]) end
                return 0
                """, Long.class), List.of(buildKey(key)), token);
    }

    /**
     * 从 Redis list 删掉已归档的消息
     * 取前 batch.size() 个元素，
     * 逐个比较：batch 的第 i 个元素是否等于 List 的第 i 个元素，只要有一个不相等，立刻返回 0
     */
    public void removePrefix(String key, List<String> batch) {
        redisTemplate.execute(new DefaultRedisScript<>("""
                local items = redis.call('LRANGE', KEYS[1], 0, #ARGV - 1)
                for i, value in ipairs(ARGV) do
                    if items[i] ~= value then return 0 end
                end
                redis.call('LTRIM', KEYS[1], #ARGV, -1)
                return 1
                """, Long.class), List.of(buildKey(key)), batch.toArray());
    }

    private String buildKey(String key) {
        return KEY_PREFIX + key;
    }
}
