package com.sunshine.orchestrator.conversation;

import com.sunshine.common.core.exception.BizException;
import com.sunshine.orchestrator.conversation.entity.ChatConversationEntity;
import com.sunshine.orchestrator.conversation.entity.ChatMessageEntity;
import com.sunshine.orchestrator.conversation.repo.ChatConversationRepository;
import com.sunshine.orchestrator.conversation.repo.ChatMessageRepository;
import com.sunshine.orchestrator.exception.OrchestratorErrorCode;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;

import java.time.Instant;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class ForkMaterializerTest {

    private static final String SRC = "conv-source";

    @Mock
    private ChatConversationRepository conversationRepo;
    @Mock
    private ChatMessageRepository messageRepo;
    @Mock
    private ForkBranchResolver forkBranchResolver;

    private ForkMaterializer materializer;

    @BeforeEach
    void setUp() {
        materializer = new ForkMaterializer(conversationRepo, messageRepo, forkBranchResolver);
        when(conversationRepo.save(any())).thenAnswer(inv -> inv.getArgument(0));
        when(messageRepo.saveAll(any())).thenAnswer(inv -> inv.getArgument(0));
    }

    private static ChatConversationEntity source(String kind) {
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

    private static ChatConversationEntity fork(String forkConvId) {
        ChatConversationEntity f = new ChatConversationEntity();
        f.setId(forkConvId);
        f.setUserId("u1");
        f.setTenantId("default");
        f.setTitle("报销流程 2");
        f.setForkedFromConvId(SRC);
        f.setForkedFromMsgId("m1");
        f.setCreatedAt(Instant.now());
        f.setUpdatedAt(Instant.now());
        return f;
    }

    private static ChatMessageEntity copy(String newId, String originId, int seq) {
        ChatMessageEntity m = new ChatMessageEntity();
        m.setId(newId);
        m.setConversationId("fork1");
        m.setOriginMsgId(originId);
        m.setSeq(seq);
        m.setRole("user");
        m.setContent("内容-" + originId);
        m.setReasoning("推理");
        m.setSteps("[{\"phase\":\"think\"}]");
        m.setContentBlocks("[{\"type\":\"text\"}]");
        m.setUsageJson("{\"totalTokens\":7}");
        m.setStatus(MessageStatus.COMPLETED);
        m.setCreatedAt(Instant.now());
        m.setUpdatedAt(Instant.now());
        return m;
    }

    @Test
    void taskKind_bindsIndependentWorktreeAndSavesForkTwice() {
        ChatConversationEntity src = source("task");
        src.setCheckoutPath("/workspace/wt-source");
        ChatConversationEntity target = fork("fork1");
        List<ChatMessageEntity> copies = List.of(copy("new1", "m1", 1), copy("new2", "m2", 2));
        when(forkBranchResolver.resolve(any(), any(), any(), any(), any())).thenReturn("/workspace/wt-forked");

        ChatConversationEntity result = materializer.materialize(src, target, copies, "u1", "default");

        assertThat(result).isSameAs(target);
        assertThat(result.getCheckoutPath()).isEqualTo("/workspace/wt-forked");
        verify(forkBranchResolver).resolve("ws1", "/workspace/wt-source", "u1", "default", "fork1");
        verify(messageRepo).saveAll(copies);
        verify(conversationRepo, times(2)).save(target);
    }

    @Test
    void chatKind_neverResolvesWorktree() {
        ChatConversationEntity src = source("chat");
        ChatConversationEntity target = fork("fork1");

        ChatConversationEntity result = materializer.materialize(src, target, List.of(copy("new1", "m1", 1)),
                "u1", "default");

        assertThat(result.getCheckoutPath()).isNull();
        verify(forkBranchResolver, never()).resolve(any(), any(), any(), any(), any());
        verify(conversationRepo).save(target);
    }

    @Test
    void messageCopies_keepSeqOriginIdStatusAndUsage() {
        ChatConversationEntity src = source("chat");
        List<ChatMessageEntity> copies = List.of(copy("new1", "m1", 1));

        materializer.materialize(src, fork("fork1"), copies, "u1", "default");

        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<ChatMessageEntity>> captor = ArgumentCaptor.forClass(List.class);
        verify(messageRepo).saveAll(captor.capture());
        ChatMessageEntity saved = captor.getValue().get(0);
        assertThat(saved.getId()).isEqualTo("new1");
        assertThat(saved.getOriginMsgId()).isEqualTo("m1");
        assertThat(saved.getSeq()).isEqualTo(1);
        assertThat(saved.getStatus()).isEqualTo(MessageStatus.COMPLETED);
        assertThat(saved.getUsageJson()).isEqualTo("{\"totalTokens\":7}");
        assertThat(saved.getContentBlocks()).isEqualTo("[{\"type\":\"text\"}]");
    }

    @Test
    void worktreeFailure_propagatesLoudly() {
        ChatConversationEntity src = source("task");
        src.setCheckoutPath("/workspace/wt-source");
        when(forkBranchResolver.resolve(any(), any(), any(), any(), any()))
                .thenThrow(new BizException(OrchestratorErrorCode.FORK_NOT_ALLOWED));

        assertThatThrownBy(() -> materializer.materialize(src, fork("fork1"),
                List.of(copy("new1", "m1", 1)), "u1", "default"))
                .isInstanceOf(BizException.class);
    }
}
