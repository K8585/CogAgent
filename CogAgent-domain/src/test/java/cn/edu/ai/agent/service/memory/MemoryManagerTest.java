package cn.edu.ai.agent.service.memory;

import cn.edu.ai.infrastructure.cache.RedisCacheService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

class MemoryManagerTest {
    private final RedisCacheService cache = mock(RedisCacheService.class);
    private final CompressMemory archive = mock(CompressMemory.class);
    private final LongTermMemory profile = mock(LongTermMemory.class);
    private final ShortTermMemory recent = new ShortTermMemory(cache, archive);
    private final MemoryManager manager = new MemoryManager(recent, archive, profile);
    private final List<String> queue = new ArrayList<>();

    @BeforeEach
    void setup() {
        when(profile.recall(anyString())).thenReturn("");
        ReflectionTestUtils.setField(manager, "maxTurns", 20);
        ReflectionTestUtils.setField(manager, "compressionEnabled", true);
        ReflectionTestUtils.setField(manager, "summaryTopK", 3);
        ReflectionTestUtils.setField(recent, "maxTurns", 20);
        ReflectionTestUtils.setField(recent, "ttlMinutes", 60);
        when(cache.tryLock(anyString(), anyString(), any())).thenReturn(true);
        when(cache.appendTurn(anyString(), anyString(), anyString(), any(), eq(0))).thenAnswer(call -> {
            queue.add(call.getArgument(1));
            queue.add(call.getArgument(2));
            return (long) queue.size();
        });
        when(cache.listRange(anyString(), eq(0L), eq(39L)))
                .thenAnswer(call -> List.copyOf(queue.subList(0, 40)));
        doAnswer(call -> {
            assertThat(queue.subList(0, 20)).isEqualTo((List<String>) call.getArgument(1));
            queue.subList(0, 20).clear();
            return null;
        }).when(cache).removePrefix(anyString(), anyList());
    }

    @Test
    void archivesNonOverlappingBatches() {
        for (int i = 1; i <= 41; i++) manager.saveTurn("user", "a", "问题" + i, "回复" + i);
        verify(archive, times(3)).archive(eq("a"), anyList());
        verify(archive).archive(eq("a"), argThat(batch -> batch.get(0).equals("user:问题21")));
        assertThat(queue).hasSize(22).startsWith("user:问题31").endsWith("assistant:回复41");
    }

    @Test
    void retriesOriginalBatchWithoutDroppingNextTurn() {
        doThrow(new IllegalStateException("模拟归档失败")).doNothing().when(archive).archive(eq("a"), anyList());
        for (int i = 1; i <= 20; i++) manager.saveTurn("user", "a", "问题" + i, "回复");
        assertThat(queue).hasSize(40);
        manager.saveTurn("user", "a", "新问题", "新回复");
        assertThat(queue).hasSize(22).startsWith("user:问题11").endsWith("user:新问题", "assistant:新回复");
    }

    @Test
    void newConversationGetsOnlyTheSameUsersProfile() {
        when(profile.recall("alice")).thenReturn("语言：中文");
        manager.saveTurn("alice", "first", "以后用中文", "好的");
        verify(profile).remember("alice", "以后用中文");
        assertThat(manager.recallMemoryContext("alice", "second", "介绍一下")).contains("语言：中文");
        assertThat(manager.recallMemoryContext("bob", "third", "介绍一下")).isEmpty();
    }

    @Test
    void recallsOnlyArchivedConversationEvenWhenWindowIsEmpty() {
        when(archive.hasArchive("a")).thenReturn(true);
        when(archive.recallByQuery("a", "继续", 3)).thenReturn(List.of("历史摘要"));
        assertThat(manager.recallMemoryContext("user", "a", "继续")).contains("历史摘要");
        assertThat(manager.recallMemoryContext("user", "b", "继续")).isEmpty();
        verify(archive, never()).recallByQuery(eq("b"), anyString(), anyInt());
    }
}
