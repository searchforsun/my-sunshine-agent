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
 * 分叉核心物化：会话行 + 截断拷贝的消息行 + task 的 worktree checkoutPath 绑定，
 * 同一事务一次提交，三者原子一致；任一步失败（DB 错误 / worktree 建不出）向上抛出，分叉整体失败。
 */
@Service
@RequiredArgsConstructor
public class ForkMaterializer {

    private static final String TASK_KIND = "task";

    private final ChatConversationRepository conversationRepo;
    private final ChatMessageRepository messageRepo;
    private final ForkBranchResolver forkBranchResolver;

    @Transactional
    public ChatConversationEntity materialize(ChatConversationEntity source, ChatConversationEntity fork,
                                              List<ChatMessageEntity> copies,
                                              String userId, String tenantId) {
        conversationRepo.save(fork);
        messageRepo.saveAll(copies);
        // task 会话必须建独立 worktree 分支，否则分支与源会话共享工作目录、互相污染文件
        if (TASK_KIND.equals(source.getKind())) {
            String checkoutPath = forkBranchResolver.resolve(
                    source.getWorkspaceId(), source.getCheckoutPath(), userId, tenantId, fork.getId());
            fork.setCheckoutPath(checkoutPath);
            conversationRepo.save(fork);
        }
        return fork;
    }
}
