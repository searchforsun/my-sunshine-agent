package com.sunshine.bff.model;

import lombok.Data;

@Data
public class ForkConversationRequest {
    /** 分叉点消息 id（必须属该会话且 status=completed） */
    private String messageId;
}
