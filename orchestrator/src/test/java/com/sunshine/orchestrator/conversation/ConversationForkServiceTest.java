package com.sunshine.orchestrator.conversation;

import com.sunshine.common.core.exception.BizException;
import com.sunshine.orchestrator.context.l1.ConversationContextL1Entity;
import com.sunshine.orchestrator.context.l1.ConversationContextL1Store;
import com.sunshine.orchestrator.context.l3.L3IngestService;
import com.sunshine.orchestrator.conversation.entity.ChatConversationEntity;
import com.sunshine.orchestrator.conversation.entity.ChatMessageEntity;
import com.sunshine.orchestrator.conversation.repo.ChatConversationRepository;
import com.sunshine.orchestrator.conversation.repo.ChatMessageRepository;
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
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.time.Instant;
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
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class ConversationForkServiceTest {

    private static final String SRC = "conv-source";

    @Mock
    private ConversationService conversationService;
    @Mock
    private ChatConversationRepository conversationRepo;
    @Mock
    private ChatMessageRepository messageRepo;
    @Mock
    private ConversationContextL1Store l1Store;
    @Mock
    private L3IngestService l3IngestService;
    @Mock
    private TaskBoardRepository taskBoardRepo;
    @Mock
    private ForkBranchResolver forkBranchResolver;

    private ConversationForkService service;

    @BeforeEach
    void setUp() {
        service = new ConversationForkService(conversationService, conversationRepo, messageRepo,
                l1Store, l3IngestService, taskBoardRepo, forkBranchResolver);
        ReflectionTestUtils.setField(service, "forkEnabled", true);
        when(conversationRepo.save(any())).thenAnswer(inv -> inv.getArgument(0));
        when(messageRepo.saveAll(any())).thenAnswer(inv -> inv.getArgument(0));
    }

    private static ChatConversationEntity conv(String kind) {
        ChatConversationEntity c = new ChatConversationEntity();
        c.setId(SRC);
        c.setUserId("u1");
        c.setTenantId("default");
        c.setTitle("报销流程");
        c.setKind(kind);
        c.setWorkspaceId("ws1");
        c.setCreatedAt(Instant.now());
        c.setUpdatedAt(Instant.now());
        return c;
    }

    private static ChatMessageEntity msg(String id, int seq, String role, String status) {
        ChatMessageEntity m = new ChatMessageEntity();
        m.setId(id);
        m.setConversationId(SRC);
        m.setSeq(seq);
        m.setRole(role);
        m.setContent("内容-" + id);
        m.setStatus(status);
        m.setCreatedAt(Instant.now());
        m.setUpdatedAt(Instant.now());
        return m;
    }

    @Test
    void chatFork_copiesPrefixOnly_andRemapsIds() {
        when(conversationService.getOwned(SRC, "u1", "default")).thenReturn(conv("chat"));
        when(messageRepo.findById("m2")).thenReturn(Optional.of(msg("m2", 2, "user", "completed")));
        when(messageRepo.findByConversationIdOrderBySeqAsc(SRC)).thenReturn(
                List.of(msg("m1", 1, "user", "completed"),
                        msg("m2", 2, "assistant", "completed"),
                        msg("m3", 3, "user", "completed")));
        when(conversationRepo.findByUserIdAndTenantIdAndTitleStartingWith("u1", "default", "报销流程 "))
                .thenReturn(List.of());
        when(l1Store.find(SRC)).thenReturn(Optional.empty());

        ChatConversationEntity fork = service.fork(SRC, "m2", "u1", "default");

        assertThat(fork.getKind()).isEqualTo("chat");
        assertThat(fork.getTitle()).isEqualTo("报销流程 2");
        assertThat(fork.getForkedFromConvId()).isEqualTo(SRC);
        assertThat(fork.getForkedFromMsgId()).isEqualTo("m2");
        assertThat(fork.getCheckoutPath()).isNull();

        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<ChatMessageEntity>> captor = ArgumentCaptor.forClass(List.class);
        verify(messageRepo).saveAll(captor.capture());
        List<ChatMessageEntity> copies = captor.getValue();
        assertThat(copies).hasSize(2);
        assertThat(copies).allSatisfy(c -> {
            assertThat(c.getConversationId()).isEqualTo(fork.getId());
            assertThat(c.getId()).isNotIn("m1", "m2");
        });
        assertThat(copies.get(0).getOriginMsgId()).isEqualTo("m1");
        assertThat(copies.get(1).getOriginMsgId()).isEqualTo("m2");
        assertThat(copies.get(0).getSeq()).isEqualTo(1);
        assertThat(copies.get(1).getSeq()).isEqualTo(2);
        verify(forkBranchResolver, never()).resolve(any(), any(), any(), any(), any());
    }

    @Test
    void taskFork_bindsForkWorktree() {
        ChatConversationEntity source = conv("task");
        source.setCheckoutPath("/workspace/wt-source");
        when(conversationService.getOwned(SRC, "u1", "default")).thenReturn(source);
        when(messageRepo.findById("m1")).thenReturn(Optional.of(msg("m1", 1, "user", "completed")));
        when(messageRepo.findByConversationIdOrderBySeqAsc(SRC)).thenReturn(List.of(msg("m1", 1, "user", "completed")));
        when(conversationRepo.findByUserIdAndTenantIdAndTitleStartingWith(anyString(), anyString(), anyString()))
                .thenReturn(List.of());
        when(l1Store.find(SRC)).thenReturn(Optional.empty());
        when(forkBranchResolver.resolve(anyString(), anyString(), anyString(), anyString(), anyString()))
                .thenReturn("/workspace/wt-forked");

        ChatConversationEntity fork = service.fork(SRC, "m1", "u1", "default");

        assertThat(fork.getCheckoutPath()).isEqualTo("/workspace/wt-forked");
        verify(forkBranchResolver).resolve("ws1", "/workspace/wt-source", "u1", "default", fork.getId());
        verify(taskBoardRepo).findByConversationId(SRC);
    }

    @Test
    void l1Inheritance_remapsIdsAndClearsPartialFarSummary() {
        when(conversationService.getOwned(SRC, "u1", "default")).thenReturn(conv("task"));
        when(messageRepo.findById("m2")).thenReturn(Optional.of(msg("m2", 2, "assistant", "completed")));
        when(messageRepo.findByConversationIdOrderBySeqAsc(SRC)).thenReturn(
                List.of(msg("m1", 1, "user", "completed"), msg("m2", 2, "assistant", "completed")));
        when(conversationRepo.findByUserIdAndTenantIdAndTitleStartingWith(anyString(), anyString(), anyString()))
                .thenReturn(List.of());
        ConversationContextL1Entity src = new ConversationContextL1Entity();
        src.setConvId(SRC);
        src.setNearN(2);
        src.setMidN(2);
        when(l1Store.find(SRC)).thenReturn(Optional.of(src));
        when(l1Store.parseMidAnswers(src)).thenReturn(Map.of("m1", "摘要1", "m3", "越界摘要"));
        when(l1Store.parseFarFoldedMsgIds(src)).thenReturn(Set.of("m1", "m3"));
        when(l1Store.parseFarSummarizedMsgIds(src, Set.of("m1", "m3"))).thenReturn(Set.of("m1", "m3"));
        when(l1Store.farSummaryOf(src)).thenReturn("历史摘要");

        service.fork(SRC, "m2", "u1", "default");

        @SuppressWarnings("unchecked")
        ArgumentCaptor<Map<String, String>> midCaptor = ArgumentCaptor.forClass(Map.class);
        @SuppressWarnings("unchecked")
        ArgumentCaptor<Set<String>> foldedCaptor = ArgumentCaptor.forClass(Set.class);
        ArgumentCaptor<String> farCaptor = ArgumentCaptor.forClass(String.class);
        verify(l1Store).upsert(anyString(), anyString(), anyString(), midCaptor.capture(),
                farCaptor.capture(), foldedCaptor.capture(), any(), anyInt(), anyInt());
        assertThat(midCaptor.getValue()).hasSize(1);
        assertThat(midCaptor.getValue().values()).containsExactly("摘要1");
        assertThat(foldedCaptor.getValue()).hasSize(1);
        assertThat(farCaptor.getValue()).isEmpty();
    }

    @Test
    void derivedInheritance_deferredUntilAfterCommit() {
        when(conversationService.getOwned(SRC, "u1", "default")).thenReturn(conv("task"));
        when(messageRepo.findById("m1")).thenReturn(Optional.of(msg("m1", 1, "user", "completed")));
        when(messageRepo.findByConversationIdOrderBySeqAsc(SRC)).thenReturn(List.of(msg("m1", 1, "user", "completed")));
        when(conversationRepo.findByUserIdAndTenantIdAndTitleStartingWith(anyString(), anyString(), anyString()))
                .thenReturn(List.of());
        ConversationContextL1Entity src = new ConversationContextL1Entity();
        src.setConvId(SRC);
        src.setNearN(2);
        src.setMidN(2);
        when(l1Store.find(SRC)).thenReturn(Optional.of(src));
        when(l1Store.parseMidAnswers(src)).thenReturn(Map.of("m1", "摘要1"));
        when(l1Store.parseFarFoldedMsgIds(src)).thenReturn(Set.of("m1"));
        when(l1Store.parseFarSummarizedMsgIds(src, Set.of("m1"))).thenReturn(Set.of("m1"));
        when(l1Store.farSummaryOf(src)).thenReturn("历史摘要");

        ChatConversationEntity fork;
        TransactionSynchronizationManager.initSynchronization();
        try {
            fork = service.fork(SRC, "m1", "u1", "default");

            // 核心事务提交前派生状态不得落库：继承写失败会污染核心事务的提交结果
            verify(l1Store, never()).find(anyString());
            verify(l1Store, never()).upsert(anyString(), anyString(), anyString(), any(), any(),
                    any(), any(), anyInt(), anyInt());
            verify(l3IngestService, never()).ingestForkBatch(anyString(), anyString(), anyString(), any());
            verify(taskBoardRepo, never()).findByConversationId(anyString());

            List<TransactionSynchronization> synchronizations = TransactionSynchronizationManager.getSynchronizations();
            assertThat(synchronizations).hasSize(1);
            synchronizations.forEach(TransactionSynchronization::afterCommit);
        } finally {
            TransactionSynchronizationManager.clearSynchronization();
        }

        verify(l1Store).find(SRC);
        @SuppressWarnings("unchecked")
        ArgumentCaptor<Map<String, String>> midCaptor = ArgumentCaptor.forClass(Map.class);
        ArgumentCaptor<String> farCaptor = ArgumentCaptor.forClass(String.class);
        verify(l1Store).upsert(anyString(), anyString(), eq(fork.getId()), midCaptor.capture(),
                farCaptor.capture(), any(), any(), anyInt(), anyInt());
        assertThat(midCaptor.getValue()).hasSize(1);
        assertThat(midCaptor.getValue()).doesNotContainKey("m1");
        assertThat(midCaptor.getValue().values()).containsExactly("摘要1");
        assertThat(farCaptor.getValue()).isEqualTo("历史摘要");
        verify(l3IngestService).ingestForkBatch(anyString(), anyString(), eq(fork.getId()), any());
        verify(taskBoardRepo).findByConversationId(SRC);
    }

    @Test
    void streamingAnchor_rejected() {
        when(conversationService.getOwned(SRC, "u1", "default")).thenReturn(conv("chat"));
        when(messageRepo.findById("m1")).thenReturn(Optional.of(msg("m1", 1, "assistant", "streaming")));

        assertThatThrownBy(() -> service.fork(SRC, "m1", "u1", "default"))
                .isInstanceOf(BizException.class);
    }

    @Test
    void anchorFromOtherConversation_rejected() {
        ChatMessageEntity foreign = msg("m1", 1, "user", "completed");
        foreign.setConversationId("other");
        when(conversationService.getOwned(SRC, "u1", "default")).thenReturn(conv("chat"));
        when(messageRepo.findById("m1")).thenReturn(Optional.of(foreign));

        assertThatThrownBy(() -> service.fork(SRC, "m1", "u1", "default"))
                .isInstanceOf(BizException.class);
    }

    @Test
    void disabled_rejected() {
        ReflectionTestUtils.setField(service, "forkEnabled", false);

        assertThatThrownBy(() -> service.fork(SRC, "m1", "u1", "default"))
                .isInstanceOf(BizException.class);
        verify(conversationService, never()).getOwned(anyString(), anyString(), anyString());
    }

    @Test
    void taskBoardSnapshots_areCopiedWithRemappedKeys() {
        when(conversationService.getOwned(SRC, "u1", "default")).thenReturn(conv("task"));
        when(messageRepo.findById("m1")).thenReturn(Optional.of(msg("m1", 1, "assistant", "completed")));
        when(messageRepo.findByConversationIdOrderBySeqAsc(SRC)).thenReturn(List.of(msg("m1", 1, "assistant", "completed")));
        when(conversationRepo.findByUserIdAndTenantIdAndTitleStartingWith(anyString(), anyString(), anyString()))
                .thenReturn(List.of());
        when(l1Store.find(SRC)).thenReturn(Optional.empty());
        when(forkBranchResolver.resolve(any(), any(), any(), any(), any())).thenReturn("/workspace/wt-forked");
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

        ChatConversationEntity fork = service.fork(SRC, "m1", "u1", "default");

        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<TaskBoardEntity>> captor = ArgumentCaptor.forClass(List.class);
        verify(taskBoardRepo).saveAll(captor.capture());
        assertThat(captor.getValue()).hasSize(1);
        TaskBoardEntity copy = captor.getValue().get(0);
        assertThat(copy.getId()).isNotEqualTo("tb1");
        assertThat(copy.getMessageId()).isNotEqualTo("m1");
        assertThat(copy.getConversationId()).isEqualTo(fork.getId());
        assertThat(copy.getItemsJson()).isEqualTo("[{\"text\":\"步骤一\"}]");
        assertThat(copy.getRevision()).isEqualTo(3);
    }
}
