package com.sunshine.orchestrator.conversation;

import com.sunshine.orchestrator.conversation.dto.ConversationDetailDto;
import com.sunshine.orchestrator.conversation.dto.ConversationSummaryDto;
import com.sunshine.orchestrator.conversation.entity.ChatConversationEntity;
import com.sunshine.orchestrator.conversation.entity.ChatMessageEntity;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class ConversationForkDtoTest {

    @Test
    void summary_exposesForkSource() {
        ChatConversationEntity conv = new ChatConversationEntity();
        conv.setId("c2");
        conv.setTitle("报销流程 2");
        conv.setKind("task");
        conv.setCreatedAt(Instant.now());
        conv.setUpdatedAt(Instant.now());
        conv.setForkedFromConvId("c1");
        conv.setForkedFromMsgId("m9");

        ConversationSummaryDto dto = ConversationSummaryDto.from(conv);

        assertThat(dto.getForkedFromConvId()).isEqualTo("c1");
    }

    @Test
    void detail_exposesForkSource() {
        ChatConversationEntity conv = new ChatConversationEntity();
        conv.setId("c2");
        conv.setTitle("报销流程 2");
        conv.setKind("task");
        conv.setCreatedAt(Instant.now());
        conv.setUpdatedAt(Instant.now());
        conv.setForkedFromConvId("c1");

        ConversationDetailDto dto = ConversationDetailDto.from(conv, List.of(), false);

        assertThat(dto.getForkedFromConvId()).isEqualTo("c1");
    }

    @Test
    void message_originMsgIdDefaultsToNull() {
        assertThat(new ChatMessageEntity().getOriginMsgId()).isNull();
    }
}
