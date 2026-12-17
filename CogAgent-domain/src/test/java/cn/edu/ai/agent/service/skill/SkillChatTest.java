package cn.edu.ai.agent.service.skill;

import cn.edu.ai.agent.service.agent.AgentOrchestrator;
import cn.edu.ai.agent.service.agent.intent.IntentRecognizer;
import cn.edu.ai.agent.service.memory.MemoryManager;
import cn.edu.ai.api.dto.ChatRequest;
import cn.edu.ai.api.dto.enums.AgentMode;
import cn.edu.ai.infrastructure.llm.ModelRouter;
import cn.edu.ai.infrastructure.trace.TraceService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import reactor.core.publisher.Flux;

import java.util.List;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class SkillChatTest {
    private final ModelRouter router = mock(ModelRouter.class);
    private final MemoryManager memory = mock(MemoryManager.class);
    private AgentOrchestrator agent;

    @BeforeEach
    void setup() {
        try (var context = new AnnotationConfigApplicationContext(SkillRegistry.class)) {
            agent = new AgentOrchestrator(new IntentRecognizer(router), memory, null, null,
                    null, null, null, router, mock(TraceService.class), context.getBean(SkillRegistry.class));
        }
    }

    private ChatResponse answer(String text) {
        return new ChatResponse(List.of(new Generation(new AssistantMessage(text))));
    }

    private ChatRequest request(String message) {
        return ChatRequest.builder().userId("alice").conversationId("demo").mode(AgentMode.DIRECT).enableRag(false)
                .message(message).build();
    }

    @Test
    void modelSeesOnlyIndexThenSelectedBody() {
        when(router.call(any(), any())).thenReturn(answer("COMPLEX_TASK|meeting-notes"), answer("完成"));
        var response = agent.chat(request("整理今天的会议"));
        assertThat(response.getUsedSkill()).isEqualTo("meeting-notes");
        var prompts = ArgumentCaptor.forClass(Prompt.class);
        verify(router, times(2)).call(prompts.capture(), any());
        assertThat(prompts.getAllValues().get(0).getContents())
                .contains("meeting-notes", "compare-options").doesNotContain("不推测人名和日期");
        assertThat(prompts.getValue().getContents()).contains("不推测人名和日期").doesNotContain("不要虚构价格");
    }

    @Test
    void explicitCommandIsNotStoredAndWorksOnStream() {
        when(router.stream(any(), any())).thenReturn(Flux.just(answer("完"), answer("成")));
        assertThat(agent.chatStream(request("/skill compare-options 你好，请对比两款产品")).collectList().block()).containsExactly("完", "成");
        verify(memory).saveTurn("alice", "demo", "你好，请对比两款产品", "完成");
        verify(router).stream(argThat(p -> p.getContents().contains("不要虚构价格")), isNull());
        verifyNoMoreInteractions(router);
    }

    @Test
    void incompleteStreamsDoNotSaveTurns() {
        when(router.stream(any(), any())).thenReturn(
                Flux.just(answer("部分")).concatWith(Flux.error(new IllegalStateException("中断"))),
                Flux.just(answer("部分")).concatWith(Flux.never()));
        var input = request("/skill compare-options 你好，请对比");
        assertThatThrownBy(() -> agent.chatStream(input).blockLast()).hasMessage("中断");
        assertThat(agent.chatStream(input).take(1).blockLast()).isEqualTo("部分");
        verify(memory, never()).saveTurn(any(), anyString(), anyString(), anyString());
    }

    @Test
    void userChoiceWinsOverModelAndUnknownSuggestionsAreIgnored() {
        when(router.call(any(), any())).thenReturn(answer("REASONING|meeting-notes"), answer("对比结果"),
                answer("REASONING|unknown"), answer("普通回答"));
        var selected = request("选一个方案");
        selected.setSkill("compare-options");
        assertThat(agent.chat(selected).getUsedSkill()).isEqualTo("compare-options");
        var next = agent.chat(request("继续"));
        assertThat(next.getUsedSkill()).isNull();
        assertThat(next.getReply()).isEqualTo("普通回答");
    }

    @Test
    void rejectsBadInputBeforeAnySideEffects() {
        assertThatIllegalArgumentException().isThrownBy(() -> agent.chat(request("/skill ../other 任务")));
        assertThatIllegalArgumentException().isThrownBy(() -> agent.chatStream(request("/skill meeting-notes")));
        var conflict = request("/skill meeting-notes 任务");
        conflict.setSkill("compare-options");
        assertThatIllegalArgumentException().isThrownBy(() -> agent.chat(conflict));
        verifyNoInteractions(router, memory);
    }
}
