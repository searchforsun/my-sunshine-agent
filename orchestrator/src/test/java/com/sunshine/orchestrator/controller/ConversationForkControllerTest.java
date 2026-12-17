package com.sunshine.orchestrator.controller;

import com.sunshine.common.core.exception.BizException;
import com.sunshine.orchestrator.conversation.ConversationForkService;
import com.sunshine.orchestrator.conversation.dto.ConversationSummaryDto;
import com.sunshine.orchestrator.conversation.entity.ChatConversationEntity;
import com.sunshine.orchestrator.exception.OrchestratorErrorCode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import reactor.core.publisher.Mono;

import java.time.Instant;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class ConversationForkControllerTest {

    @Mock
    private ConversationForkService forkService;

    @Test
    void fork_returnsForkSummary() {
        ChatConversationEntity fork = new ChatConversationEntity();
        fork.setId("conv-fork");
        fork.setTitle("报销流程 2");
        fork.setKind("task");
        fork.setForkedFromConvId("conv-source");
        fork.setCreatedAt(Instant.now());
        fork.setUpdatedAt(Instant.now());
        when(forkService.fork("conv-source", "m9", "u1", "default")).thenReturn(fork);

        ConversationController controller = new ConversationController(null, forkService);
        ConversationSummaryDto dto = controller.fork("conv-source", Map.of("messageId", "m9"), "u1", "default").block();

        assertThat(dto).isNotNull();
        assertThat(dto.getId()).isEqualTo("conv-fork");
        assertThat(dto.getForkedFromConvId()).isEqualTo("conv-source");
    }

    @Test
    void fork_withoutBody_rejectsAsNotAllowed() {
        ConversationController controller = new ConversationController(null, forkService);

        assertRejectedAsNotAllowed(controller.fork("conv-source", null, "u1", "default"));
    }

    @Test
    void fork_withBodyMissingAnchor_rejectsAsNotAllowed() {
        ConversationController controller = new ConversationController(null, forkService);

        assertRejectedAsNotAllowed(controller.fork("conv-source", Map.of(), "u1", "default"));
    }

    @Test
    void fork_withNonStringAnchor_rejectsAsNotAllowed() {
        ConversationController controller = new ConversationController(null, forkService);

        assertRejectedAsNotAllowed(controller.fork("conv-source", Map.of("messageId", 123), "u1", "default"));
    }

    /** 锚点缺失/非字符串必须在 controller 内拒绝：service 一旦被调用就会 findById(null) 抛 500 */
    private void assertRejectedAsNotAllowed(Mono<ConversationSummaryDto> result) {
        assertThatThrownBy(result::block)
                .isInstanceOf(BizException.class)
                .satisfies(ex -> {
                    BizException biz = (BizException) ex;
                    assertThat(biz.getErrorCode()).isEqualTo(OrchestratorErrorCode.FORK_NOT_ALLOWED);
                    assertThat(biz.getErrorCode().getCode()).isEqualTo(400);
                    assertThat(biz.getErrorCode().getKey()).isEqualTo("orch_fork_not_allowed");
                });
        verify(forkService, never()).fork(any(), any(), any(), any());
    }
}
