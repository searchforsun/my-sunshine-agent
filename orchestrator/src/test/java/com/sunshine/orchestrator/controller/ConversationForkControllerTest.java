package com.sunshine.orchestrator.controller;

import com.sunshine.orchestrator.conversation.ConversationForkService;
import com.sunshine.orchestrator.conversation.dto.ConversationSummaryDto;
import com.sunshine.orchestrator.conversation.entity.ChatConversationEntity;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;

import java.time.Instant;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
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
}
