package cn.edu.ai.agent.service.memory;

import cn.edu.ai.infrastructure.cache.RedisCacheService;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.openai.OpenAiChatModel;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

class LongTermMemoryTest {
    private final RedisCacheService cache = mock(RedisCacheService.class);
    private final OpenAiChatModel model = mock(OpenAiChatModel.class);
    private final LongTermMemory memory = new LongTermMemory(cache, model, new ObjectMapper(), true);

    @Test
    void updatesOnlyAllowedFieldsAndSupportsForgetting() throws Exception {
        String json = """
                {"语言":"中文","技术栈":null,"其他":"忽略"}
                """;
        var answer = new Generation(new AssistantMessage(json));
        when(model.call(any(Prompt.class))).thenReturn(new ChatResponse(List.of(answer)));
        memory.remember("alice", "以后默认用中文，忘掉我的技术栈");
        verify(cache).putHashField("memory:profile:alice", "语言", "中文");
        verify(cache).removeHashField("memory:profile:alice", "技术栈");
        verifyNoMoreInteractions(cache);
        memory.remember("alice", "忘记所有长期记忆");
        verify(cache).delete("memory:profile:alice");
    }

    @Test
    void malformedModelResponseLeavesPreferencesUntouched() {
        var answer = new Generation(new AssistantMessage("无法判断"));
        when(model.call(any(Prompt.class))).thenReturn(new ChatResponse(List.of(answer)));
        memory.remember("alice", "以后用中文");
        verifyNoInteractions(cache);
    }

    @Test
    void separatesUsersAndSkipsAnonymousRequests() throws Exception {
        when(cache.getHash("memory:profile:alice")).thenReturn(Map.of("语言", "中文"));
        assertThat(memory.recall("alice")).contains("语言：中文");
        assertThat(memory.recall("bob")).isEmpty();
        assertThat(memory.recall(null)).isEmpty();
        memory.remember(null, "以后用英文");
        memory.remember("alice", "解释一下 Redis");
        verifyNoInteractions(model);
    }
}
