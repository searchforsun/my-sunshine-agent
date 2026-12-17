package com.sunshine.orchestrator.conversation;

import com.sunshine.orchestrator.conversation.entity.ChatConversationEntity;
import com.sunshine.orchestrator.conversation.entity.ChatMessageEntity;
import com.sunshine.orchestrator.conversation.repo.ChatConversationRepository;
import com.sunshine.orchestrator.conversation.repo.ChatMessageRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;

/**
 * 分叉核心物化：会话行 + 截断拷贝的消息行，同一事务一次提交，两者原子一致，任一步失败向上抛出，分叉整体失败。
 * task 会话 checkoutPath 在构造阶段已继承源会话（文件态共享同一分支）。
 */
@Service
@RequiredArgsConstructor
public class ForkMaterializer {

    private final ChatConversationRepository conversationRepo;
    private final ChatMessageRepository messageRepo;

    @Transactional
    public ChatConversationEntity materialize(ChatConversationEntity source, ChatConversationEntity fork,
                                              List<ChatMessageEntity> copies,
                                              String userId, String tenantId) {
        conversationRepo.save(fork);
        messageRepo.saveAll(copies);
        return fork;
    }
}
