package com.sunshine.orchestrator.conversation;

import com.sunshine.common.core.exception.BizException;
import com.sunshine.orchestrator.conversation.entity.ChatConversationEntity;
import com.sunshine.orchestrator.conversation.entity.ChatMessageEntity;
import com.sunshine.orchestrator.conversation.repo.ChatConversationRepository;
import com.sunshine.orchestrator.conversation.repo.ChatMessageRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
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
    private ForkMaterializer forkMaterializer;
    @Mock
    private ForkStateInheritor forkStateInheritor;

    private ConversationForkService service;

    @BeforeEach
    void setUp() {
        service = new ConversationForkService(conversationService, conversationRepo, messageRepo,
                forkMaterializer, forkStateInheritor);
        ReflectionTestUtils.setField(service, "forkEnabled", true);
        // 物化是独立事务 bean：编排测试只关心交给它的入参，物化结果原样回抛
        when(forkMaterializer.materialize(any(), any(), any(), anyString(), anyString()))
                .thenAnswer(inv -> inv.getArgument(1));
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

    @SuppressWarnings("unchecked")
    private List<ChatMessageEntity> capturedCopies() {
        ArgumentCaptor<List<ChatMessageEntity>> captor = ArgumentCaptor.forClass(List.class);
        verify(forkMaterializer).materialize(any(), any(), captor.capture(), anyString(), anyString());
        return captor.getValue();
    }

    @Test
    void chatFork_copiesPrefixOnly_andRemapsIds() {
        when(conversationService.getOwned(SRC, "u1", "default")).thenReturn(conv("chat"));
        when(messageRepo.findById("m2")).thenReturn(Optional.of(msg("m2", 2, "user", "completed")));
        when(messageRepo.findByConversationIdOrderBySeqAsc(SRC)).thenReturn(
                List.of(msg("m1", 1, "user", "completed"),
                        msg("m2", 2, "assistant", "completed"),
                        msg("m3", 3, "user", "completed")));
        when(conversationRepo.findByUserIdAndTenantIdAndTitleStartingWith(eq("u1"), eq("default"), anyString()))
                .thenReturn(List.of());

        ChatConversationEntity fork = service.fork(SRC, "m2", "u1", "default");

        assertThat(fork.getKind()).isEqualTo("chat");
        assertThat(fork.getTitle()).isEqualTo("（1）报销流程");
        assertThat(fork.getForkedFromConvId()).isEqualTo(SRC);
        assertThat(fork.getForkedFromMsgId()).isEqualTo("m2");
        assertThat(fork.getCheckoutPath()).isNull();

        List<ChatMessageEntity> copies = capturedCopies();
        assertThat(copies).hasSize(2);
        assertThat(copies).allSatisfy(c -> {
            assertThat(c.getConversationId()).isEqualTo(fork.getId());
            assertThat(c.getId()).isNotIn("m1", "m2");
        });
        assertThat(copies.get(0).getOriginMsgId()).isEqualTo("m1");
        assertThat(copies.get(1).getOriginMsgId()).isEqualTo("m2");
        assertThat(copies.get(0).getSeq()).isEqualTo(1);
        assertThat(copies.get(1).getSeq()).isEqualTo(2);
        assertThat(copies.get(0).getUpdatedAt()).isNotNull();
    }

    @Test
    void materializerReceivesSourceAndOwnerContext() {
        ChatConversationEntity source = conv("chat");
        when(conversationService.getOwned(SRC, "u1", "default")).thenReturn(source);
        when(messageRepo.findById("m1")).thenReturn(Optional.of(msg("m1", 1, "user", "completed")));
        when(messageRepo.findByConversationIdOrderBySeqAsc(SRC)).thenReturn(List.of(msg("m1", 1, "user", "completed")));
        when(conversationRepo.findByUserIdAndTenantIdAndTitleStartingWith(anyString(), anyString(), anyString()))
                .thenReturn(List.of());

        service.fork(SRC, "m1", "u1", "default");

        verify(forkMaterializer).materialize(eq(source), any(), any(), eq("u1"), eq("default"));
    }

    @Test
    void taskFork_returnsMaterializerResultWithBoundCheckoutPath() {
        ChatConversationEntity source = conv("task");
        source.setCheckoutPath("/workspace/wt-source");
        when(conversationService.getOwned(SRC, "u1", "default")).thenReturn(source);
        when(messageRepo.findById("m1")).thenReturn(Optional.of(msg("m1", 1, "user", "completed")));
        when(messageRepo.findByConversationIdOrderBySeqAsc(SRC)).thenReturn(List.of(msg("m1", 1, "user", "completed")));
        when(conversationRepo.findByUserIdAndTenantIdAndTitleStartingWith(anyString(), anyString(), anyString()))
                .thenReturn(List.of());
        when(forkMaterializer.materialize(any(), any(), any(), anyString(), anyString())).thenAnswer(inv -> {
            ChatConversationEntity fork = inv.getArgument(1);
            fork.setCheckoutPath("/workspace/wt-forked");
            return fork;
        });

        ChatConversationEntity fork = service.fork(SRC, "m1", "u1", "default");

        assertThat(fork.getKind()).isEqualTo("task");
        assertThat(fork.getCheckoutPath()).isEqualTo("/workspace/wt-forked");
    }

    @Test
    void forkOfFork_usesBaseTitleWithoutStackingSuffix() {
        ChatConversationEntity source = conv("chat");
        source.setTitle("（2）报销流程");
        source.setForkedFromConvId("conv-earlier");
        ChatConversationEntity sibling = conv("chat");
        sibling.setTitle("（2）报销流程");
        when(conversationService.getOwned(SRC, "u1", "default")).thenReturn(source);
        when(messageRepo.findById("m1")).thenReturn(Optional.of(msg("m1", 1, "user", "completed")));
        when(messageRepo.findByConversationIdOrderBySeqAsc(SRC)).thenReturn(List.of(msg("m1", 1, "user", "completed")));
        when(conversationRepo.findByUserIdAndTenantIdAndTitleStartingWith(eq("u1"), eq("default"), anyString()))
                .thenReturn(List.of(sibling));

        ChatConversationEntity fork = service.fork(SRC, "m1", "u1", "default");

        // 源「（2）报销流程」剥前缀回归基名，同级已占用序号 2 → 新序号 3
        assertThat(fork.getTitle()).isEqualTo("（3）报销流程");
    }

    private static ChatConversationEntity titled(String title) {
        ChatConversationEntity c = new ChatConversationEntity();
        c.setTitle(title);
        return c;
    }

    private ChatConversationEntity forkWithSiblings(ChatConversationEntity source,
                                                    List<ChatConversationEntity> siblings) {
        when(conversationService.getOwned(SRC, "u1", "default")).thenReturn(source);
        when(messageRepo.findById("m1")).thenReturn(Optional.of(msg("m1", 1, "user", "completed")));
        when(messageRepo.findByConversationIdOrderBySeqAsc(SRC)).thenReturn(List.of(msg("m1", 1, "user", "completed")));
        when(conversationRepo.findByUserIdAndTenantIdAndTitleStartingWith(eq("u1"), eq("default"), anyString()))
                .thenReturn(siblings);
        return service.fork(SRC, "m1", "u1", "default");
    }

    @Test
    void nextForkTitle_firstBranchPrependsOne() {
        ChatConversationEntity source = conv("chat");
        source.setTitle("报销流程");

        assertThat(forkWithSiblings(source, List.of()).getTitle()).isEqualTo("（1）报销流程");
    }

    @Test
    void nextForkTitle_usesHighestOccupiedNumberPlusOne() {
        ChatConversationEntity source = conv("chat");
        source.setTitle("报销流程");

        ChatConversationEntity fork = forkWithSiblings(source,
                List.of(titled("（1）报销流程"), titled("（3）报销流程")));

        assertThat(fork.getTitle()).isEqualTo("（4）报销流程");
    }

    @Test
    void nextForkTitle_forkSourceRegressesToBaseName() {
        ChatConversationEntity source = conv("chat");
        source.setTitle("（1）报销流程");
        source.setForkedFromConvId("conv-earlier");

        // 基名回归「报销流程」：候选是「（1）报销流程」，而非叠加成「（2）（1）报销流程」
        ChatConversationEntity fork = forkWithSiblings(source, List.of(titled("（1）报销流程")));

        assertThat(fork.getTitle()).isEqualTo("（2）报销流程");
    }

    @Test
    void nextForkTitle_nonForkSourceKeepsTrailingNumberInBase() {
        ChatConversationEntity source = conv("chat");
        source.setTitle("季度报告 2026");

        assertThat(forkWithSiblings(source, List.of()).getTitle()).isEqualTo("（1）季度报告 2026");
    }

    @Test
    void nextForkTitle_truncatesBaseToTotalLengthLimit() {
        String longTitle = "长".repeat(200);
        ChatConversationEntity source = conv("chat");
        source.setTitle(longTitle);

        ChatConversationEntity fork = forkWithSiblings(source, List.of(titled("（1）" + longTitle)));

        assertThat(fork.getTitle()).hasSizeLessThanOrEqualTo(128);
        assertThat(fork.getTitle()).startsWith("（2）");
    }

    @Test
    void nextForkTitle_renamedForkNotCounted() {
        ChatConversationEntity source = conv("chat");
        source.setTitle("报销流程");

        // 用户改过名的 fork（基名不符）不计入递增链，首个分支序号仍为 1
        assertThat(forkWithSiblings(source, List.of(titled("（1）别的名字"))).getTitle()).isEqualTo("（1）报销流程");
    }

    @Test
    void inherits_areDelegatedWithRemappedIdMap() {
        when(conversationService.getOwned(SRC, "u1", "default")).thenReturn(conv("task"));
        when(messageRepo.findById("m2")).thenReturn(Optional.of(msg("m2", 2, "assistant", "completed")));
        when(messageRepo.findByConversationIdOrderBySeqAsc(SRC)).thenReturn(
                List.of(msg("m1", 1, "user", "completed"), msg("m2", 2, "assistant", "completed")));
        when(conversationRepo.findByUserIdAndTenantIdAndTitleStartingWith(anyString(), anyString(), anyString()))
                .thenReturn(List.of());

        ChatConversationEntity fork = service.fork(SRC, "m2", "u1", "default");

        @SuppressWarnings("unchecked")
        ArgumentCaptor<Map<String, String>> idMapCaptor = ArgumentCaptor.forClass(Map.class);
        verify(forkStateInheritor).inheritL1(eq(SRC), eq(fork.getId()), eq("u1"), eq("default"),
                idMapCaptor.capture());
        Map<String, String> idMap = idMapCaptor.getValue();
        List<ChatMessageEntity> copies = capturedCopies();
        assertThat(idMap).containsOnlyKeys("m1", "m2");
        assertThat(idMap.get("m1")).isEqualTo(copies.get(0).getId());
        assertThat(idMap.get("m2")).isEqualTo(copies.get(1).getId());

        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<ChatMessageEntity>> prefixCaptor = ArgumentCaptor.forClass(List.class);
        verify(forkStateInheritor).inheritL3(eq("u1"), eq("default"), eq(fork.getId()),
                prefixCaptor.capture(), eq(idMap), eq("task"));
        assertThat(prefixCaptor.getValue()).extracting(ChatMessageEntity::getId).containsExactly("m1", "m2");
        verify(forkStateInheritor).inheritTaskBoard(SRC, fork.getId(), "u1", "default", idMap);
    }

    @Test
    void inheritanceFailure_degradesWithoutBreakingFork() {
        when(conversationService.getOwned(SRC, "u1", "default")).thenReturn(conv("task"));
        when(messageRepo.findById("m1")).thenReturn(Optional.of(msg("m1", 1, "user", "completed")));
        when(messageRepo.findByConversationIdOrderBySeqAsc(SRC)).thenReturn(List.of(msg("m1", 1, "user", "completed")));
        when(conversationRepo.findByUserIdAndTenantIdAndTitleStartingWith(anyString(), anyString(), anyString()))
                .thenReturn(List.of());
        doThrow(new IllegalStateException("L1 down")).when(forkStateInheritor)
                .inheritL1(anyString(), anyString(), anyString(), anyString(), any());
        doThrow(new IllegalStateException("L3 down")).when(forkStateInheritor)
                .inheritL3(anyString(), anyString(), anyString(), any(), any(), anyString());
        doThrow(new IllegalStateException("board down")).when(forkStateInheritor)
                .inheritTaskBoard(anyString(), anyString(), anyString(), anyString(), any());

        ChatConversationEntity fork = service.fork(SRC, "m1", "u1", "default");

        assertThat(fork).isNotNull();
        assertThat(fork.getKind()).isEqualTo("task");
        assertThat(fork.getForkedFromConvId()).isEqualTo(SRC);
        verify(forkStateInheritor).inheritL1(anyString(), anyString(), anyString(), anyString(), any());
        verify(forkStateInheritor).inheritL3(anyString(), anyString(), anyString(), any(), any(), anyString());
        verify(forkStateInheritor).inheritTaskBoard(anyString(), anyString(), anyString(), anyString(), any());
    }

    @Test
    void firstInheritanceFailure_doesNotSkipLaterBlocks() {
        when(conversationService.getOwned(SRC, "u1", "default")).thenReturn(conv("chat"));
        when(messageRepo.findById("m1")).thenReturn(Optional.of(msg("m1", 1, "user", "completed")));
        when(messageRepo.findByConversationIdOrderBySeqAsc(SRC)).thenReturn(List.of(msg("m1", 1, "user", "completed")));
        when(conversationRepo.findByUserIdAndTenantIdAndTitleStartingWith(anyString(), anyString(), anyString()))
                .thenReturn(List.of());
        doThrow(new IllegalStateException("L1 down")).when(forkStateInheritor)
                .inheritL1(anyString(), anyString(), anyString(), anyString(), any());

        service.fork(SRC, "m1", "u1", "default");

        verify(forkStateInheritor).inheritL3(anyString(), anyString(), anyString(), any(), any(), anyString());
        verify(forkStateInheritor).inheritTaskBoard(anyString(), anyString(), anyString(), anyString(), any());
    }

    @Test
    void streamingAnchor_rejected() {
        when(conversationService.getOwned(SRC, "u1", "default")).thenReturn(conv("chat"));
        when(messageRepo.findById("m1")).thenReturn(Optional.of(msg("m1", 1, "assistant", "streaming")));

        assertThatThrownBy(() -> service.fork(SRC, "m1", "u1", "default"))
                .isInstanceOf(BizException.class);
        verify(forkMaterializer, never()).materialize(any(), any(), any(), anyString(), anyString());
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
}
