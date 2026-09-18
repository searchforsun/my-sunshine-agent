package com.sunshine.orchestrator.conversation;

import com.sunshine.orchestrator.context.l1.ConversationContextL1Entity;
import com.sunshine.orchestrator.context.l1.ConversationContextL1Store;
import com.sunshine.orchestrator.context.l3.L3IngestService;
import com.sunshine.orchestrator.conversation.entity.ChatMessageEntity;
import com.sunshine.orchestrator.taskboard.TaskBoardEntity;
import com.sunshine.orchestrator.taskboard.TaskBoardRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class ForkStateInheritorTest {

    private static final String SRC = "conv-source";
    private static final String FORK = "conv-fork";

    @Mock
    private ConversationContextL1Store l1Store;
    @Mock
    private L3IngestService l3IngestService;
    @Mock
    private TaskBoardRepository taskBoardRepo;

    private ForkStateInheritor inheritor;

    @BeforeEach
    void setUp() {
        inheritor = new ForkStateInheritor(l1Store, l3IngestService, taskBoardRepo);
    }

    /** 源消息 m1 -> 新消息 new1、m2 -> new2；m3 是分支外的消息，不应被继承 */
    private static Map<String, String> idMap() {
        Map<String, String> map = new LinkedHashMap<>();
        map.put("m1", "new1");
        map.put("m2", "new2");
        return map;
    }

    private static ChatMessageEntity msg(String id, String body) {
        ChatMessageEntity m = new ChatMessageEntity();
        m.setId(id);
        m.setConversationId(SRC);
        m.setSeq(1);
        m.setRole("user");
        m.setContent(body);
        m.setStatus(MessageStatus.COMPLETED);
        m.setCreatedAt(Instant.parse("2026-09-18T08:00:00Z"));
        m.setUpdatedAt(Instant.parse("2026-09-18T08:00:00Z"));
        return m;
    }

    private static ConversationContextL1Entity l1Source() {
        ConversationContextL1Entity src = new ConversationContextL1Entity();
        src.setConvId(SRC);
        src.setNearN(2);
        src.setMidN(2);
        return src;
    }

    @Test
    void l1Inheritance_remapsIdsAndClearsPartialFarSummary() {
        ConversationContextL1Entity src = l1Source();
        when(l1Store.find(SRC)).thenReturn(Optional.of(src));
        when(l1Store.parseMidAnswers(src)).thenReturn(Map.of("m1", "摘要1", "m3", "越界摘要"));
        when(l1Store.parseFarFoldedMsgIds(src)).thenReturn(Set.of("m1", "m3"));
        when(l1Store.parseFarSummarizedMsgIds(src, Set.of("m1", "m3"))).thenReturn(Set.of("m1", "m3"));
        when(l1Store.farSummaryOf(src)).thenReturn("历史摘要");

        inheritor.inheritL1(SRC, FORK, "u1", "default", idMap());

        @SuppressWarnings("unchecked")
        ArgumentCaptor<Map<String, String>> midCaptor = ArgumentCaptor.forClass(Map.class);
        @SuppressWarnings("unchecked")
        ArgumentCaptor<Set<String>> foldedCaptor = ArgumentCaptor.forClass(Set.class);
        ArgumentCaptor<String> farCaptor = ArgumentCaptor.forClass(String.class);
        verify(l1Store).upsert(eq("u1"), eq("default"), eq(FORK), midCaptor.capture(),
                farCaptor.capture(), foldedCaptor.capture(), any(), anyInt(), anyInt());
        assertThat(midCaptor.getValue()).containsOnlyKeys("new1");
        assertThat(midCaptor.getValue().values()).containsExactly("摘要1");
        assertThat(foldedCaptor.getValue()).containsExactly("new1");
        assertThat(farCaptor.getValue()).isEmpty();
    }

    @Test
    void l1Inheritance_keepsFarSummaryWhenAllCoveredMessagesAreInsideBranch() {
        ConversationContextL1Entity src = l1Source();
        when(l1Store.find(SRC)).thenReturn(Optional.of(src));
        when(l1Store.parseMidAnswers(src)).thenReturn(Map.of());
        when(l1Store.parseFarFoldedMsgIds(src)).thenReturn(Set.of("m1"));
        when(l1Store.parseFarSummarizedMsgIds(src, Set.of("m1"))).thenReturn(Set.of("m1"));
        when(l1Store.farSummaryOf(src)).thenReturn("历史摘要");

        inheritor.inheritL1(SRC, FORK, "u1", "default", idMap());

        ArgumentCaptor<String> farCaptor = ArgumentCaptor.forClass(String.class);
        verify(l1Store).upsert(anyString(), anyString(), anyString(), any(), farCaptor.capture(),
                any(), any(), anyInt(), anyInt());
        assertThat(farCaptor.getValue()).isEqualTo("历史摘要");
    }

    @Test
    void l1Inheritance_withoutSourceState_isNoOp() {
        when(l1Store.find(SRC)).thenReturn(Optional.empty());

        inheritor.inheritL1(SRC, FORK, "u1", "default", idMap());

        verify(l1Store, never()).upsert(anyString(), anyString(), anyString(), any(), anyString(),
                any(), any(), anyInt(), anyInt());
    }

    @Test
    void l1Failure_propagatesToOrchestratorForDegradation() {
        when(l1Store.find(SRC)).thenThrow(new IllegalStateException("L1 down"));

        assertThatThrownBy(() -> inheritor.inheritL1(SRC, FORK, "u1", "default", idMap()))
                .isInstanceOf(IllegalStateException.class);
    }

    @Test
    void l3Inheritance_remapsBodyIdsToNewMessages() {
        List<ChatMessageEntity> prefix = List.of(msg("m1", "正文一"), msg("m2", "正文二"));

        inheritor.inheritL3("u1", "default", FORK, prefix, idMap(), "task");

        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<L3IngestService.ForkBody>> captor = ArgumentCaptor.forClass(List.class);
        verify(l3IngestService).ingestForkBatch(eq("u1"), eq("default"), eq(FORK), captor.capture());
        assertThat(captor.getValue()).hasSize(2);
        assertThat(captor.getValue().get(0).msgId()).isEqualTo("new1");
        assertThat(captor.getValue().get(0).content()).isEqualTo("正文一");
        assertThat(captor.getValue().get(0).createdAtMs()).isEqualTo(Instant.parse("2026-09-18T08:00:00Z").toEpochMilli());
        assertThat(captor.getValue().get(0).scene()).isEqualTo("task");
        assertThat(captor.getValue().get(1).msgId()).isEqualTo("new2");
    }

    @Test
    void l3Inheritance_forwardsChatSceneSoBodyLayerStaysRetired() {
        inheritor.inheritL3("u1", "default", FORK, List.of(msg("m1", "正文一")), idMap(), "chat");

        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<L3IngestService.ForkBody>> captor = ArgumentCaptor.forClass(List.class);
        verify(l3IngestService).ingestForkBatch(anyString(), anyString(), anyString(), captor.capture());
        assertThat(captor.getValue()).singleElement()
                .satisfies(body -> assertThat(body.scene()).isEqualTo("chat"));
    }

    @Test
    void l3Inheritance_skipsBlankBodies() {
        inheritor.inheritL3("u1", "default", FORK, List.of(msg("m1", "  "), msg("m2", "正文二")),
                idMap(), "task");

        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<L3IngestService.ForkBody>> captor = ArgumentCaptor.forClass(List.class);
        verify(l3IngestService).ingestForkBatch(anyString(), anyString(), anyString(), captor.capture());
        assertThat(captor.getValue()).extracting(L3IngestService.ForkBody::msgId).containsExactly("new2");
    }

    @Test
    void l3Failure_propagatesToOrchestratorForDegradation() {
        doThrow(new IllegalStateException("rag down")).when(l3IngestService)
                .ingestForkBatch(anyString(), anyString(), anyString(), any());

        assertThatThrownBy(() -> inheritor.inheritL3("u1", "default", FORK,
                List.of(msg("m1", "正文一")), idMap(), "task"))
                .isInstanceOf(IllegalStateException.class);
    }

    @Test
    void taskBoardSnapshots_areCopiedWithRemappedKeys() {
        TaskBoardEntity snapshot = new TaskBoardEntity();
        snapshot.setId("tb1");
        snapshot.setMessageId("m1");
        snapshot.setConversationId(SRC);
        snapshot.setTenantId("default");
        snapshot.setUserId("u1");
        snapshot.setRevision(3);
        snapshot.setItemsJson("[{\"text\":\"步骤一\"}]");
        snapshot.setCreatedAt(Instant.now());
        snapshot.setUpdatedAt(Instant.now());
        when(taskBoardRepo.findByConversationId(SRC)).thenReturn(List.of(snapshot));

        inheritor.inheritTaskBoard(SRC, FORK, "u1", "default", idMap());

        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<TaskBoardEntity>> captor = ArgumentCaptor.forClass(List.class);
        verify(taskBoardRepo).saveAll(captor.capture());
        assertThat(captor.getValue()).hasSize(1);
        TaskBoardEntity copy = captor.getValue().get(0);
        assertThat(copy.getId()).isNotEqualTo("tb1");
        assertThat(copy.getMessageId()).isEqualTo("new1");
        assertThat(copy.getConversationId()).isEqualTo(FORK);
        assertThat(copy.getUserId()).isEqualTo("u1");
        assertThat(copy.getItemsJson()).isEqualTo("[{\"text\":\"步骤一\"}]");
        assertThat(copy.getRevision()).isEqualTo(3);
    }

    @Test
    void taskBoardSnapshots_outsideBranchPrefix_areSkipped() {
        TaskBoardEntity insideBranch = new TaskBoardEntity();
        insideBranch.setId("tb1");
        insideBranch.setMessageId("m2");
        insideBranch.setItemsJson("[{\"text\":\"步骤一\"}]");
        TaskBoardEntity outsideBranch = new TaskBoardEntity();
        outsideBranch.setId("tb2");
        outsideBranch.setMessageId("m3");
        outsideBranch.setItemsJson("[{\"text\":\"步骤二\"}]");
        when(taskBoardRepo.findByConversationId(SRC)).thenReturn(List.of(insideBranch, outsideBranch));

        inheritor.inheritTaskBoard(SRC, FORK, "u1", "default", idMap());

        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<TaskBoardEntity>> captor = ArgumentCaptor.forClass(List.class);
        verify(taskBoardRepo).saveAll(captor.capture());
        assertThat(captor.getValue()).extracting(TaskBoardEntity::getMessageId).containsExactly("new2");
    }

    @Test
    void taskBoardFailure_propagatesToOrchestratorForDegradation() {
        when(taskBoardRepo.findByConversationId(SRC)).thenThrow(new IllegalStateException("board down"));

        assertThatThrownBy(() -> inheritor.inheritTaskBoard(SRC, FORK, "u1", "default", idMap()))
                .isInstanceOf(IllegalStateException.class);
    }
}
