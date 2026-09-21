package com.sunshine.orchestrator.conversation;

import com.sunshine.common.core.exception.BizException;
import com.sunshine.orchestrator.conversation.entity.ChatConversationEntity;
import com.sunshine.orchestrator.conversation.entity.ChatMessageEntity;
import com.sunshine.orchestrator.conversation.repo.ChatConversationRepository;
import com.sunshine.orchestrator.conversation.repo.ChatMessageRepository;
import com.sunshine.orchestrator.exception.OrchestratorErrorCode;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 会话/任务分叉编排：校验 → 截断拷贝构造 → 核心物化（{@link ForkMaterializer} 单事务提交）
 * → 派生状态继承（{@link ForkStateInheritor}，逐块独立事务、独立降级）。读路径零改动（分支即普通会话）。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class ConversationForkService {

    private static final Pattern LEADING_NUMBER = Pattern.compile("^（(\\d+)）\\s*(.*)$");
    private static final int TITLE_MAX_LENGTH = 128;
    private static final String DEFAULT_TITLE = "新对话";
    /** 「（N）」前缀首字符，作仓储前缀查询的粗过滤面（精确序号在内存中比对） */
    private static final String TITLE_QUERY_PREFIX = "（";

    private final ConversationService conversationService;
    private final ChatConversationRepository conversationRepo;
    private final ChatMessageRepository messageRepo;
    private final ForkMaterializer forkMaterializer;
    private final ForkStateInheritor forkStateInheritor;

    @Value("${agent.fork.enabled:true}")
    private boolean forkEnabled;

    public ChatConversationEntity fork(String sourceConvId, String messageId, String userId, String tenantId) {
        if (!forkEnabled) {
            throw new BizException(OrchestratorErrorCode.FORK_NOT_ALLOWED);
        }
        ChatConversationEntity source = conversationService.getOwned(sourceConvId, userId, tenantId);
        ChatMessageEntity anchor = requireAnchor(sourceConvId, messageId);
        List<ChatMessageEntity> prefix = messageRepo.findByConversationIdOrderBySeqAsc(sourceConvId).stream()
                .filter(m -> m.getSeq() <= anchor.getSeq())
                .toList();

        Instant now = Instant.now();
        String forkConvId = newId();
        Map<String, String> idMap = remapIds(prefix);
        List<ChatMessageEntity> copies = new ArrayList<>(prefix.size());
        for (ChatMessageEntity m : prefix) {
            copies.add(copyMessage(m, idMap.get(m.getId()), forkConvId, now));
        }

        // 核心物化单事务提交：会话行 + 消息拷贝 + task 的 checkoutPath 绑定原子一致，失败必须让分叉整体失败
        ChatConversationEntity fork = forkMaterializer.materialize(
                source, buildForkConversation(source, forkConvId, messageId, userId, tenantId, now),
                copies, userId, tenantId);

        // 派生继承在核心物化提交后逐块执行。捕获必须留在事务方法之外：写失败已把该块自身的事务
        // 标记 rollback-only，块内自捕获无法自愈（提交时仍抛 UnexpectedRollbackException 逸出），
        // 故由编排侧捕获 → 仅告警降级，不回滚核心、不阻断分叉。
        try {
            forkStateInheritor.inheritL1(sourceConvId, forkConvId, userId, tenantId, idMap);
        } catch (Exception e) {
            log.warn("[Fork] L1 继承失败 {} -> {}", sourceConvId, forkConvId, e);
        }
        try {
            forkStateInheritor.inheritL3(userId, tenantId, forkConvId, prefix, idMap, source.getKind());
        } catch (Exception e) {
            log.warn("[Fork] L3 重挂失败 conv={}", forkConvId, e);
        }
        try {
            forkStateInheritor.inheritTaskBoard(sourceConvId, forkConvId, userId, tenantId, idMap);
        } catch (Exception e) {
            log.warn("[Fork] task_board 继承失败 {} -> {}", sourceConvId, forkConvId, e);
        }

        log.info("[Fork] {} -> {} anchor={} messages={} kind={}",
                sourceConvId, forkConvId, messageId, copies.size(), source.getKind());
        return fork;
    }

    private ChatMessageEntity requireAnchor(String sourceConvId, String messageId) {
        ChatMessageEntity anchor = messageRepo.findById(messageId)
                .orElseThrow(() -> new BizException(OrchestratorErrorCode.FORK_NOT_ALLOWED));
        // 分叉点必须属本会话且已终态：streaming 行内容不完整，拷贝出去会得到半截历史
        if (!sourceConvId.equals(anchor.getConversationId())
                || !MessageStatus.COMPLETED.equals(anchor.getStatus())) {
            throw new BizException(OrchestratorErrorCode.FORK_NOT_ALLOWED);
        }
        return anchor;
    }

    private ChatConversationEntity buildForkConversation(ChatConversationEntity source, String forkConvId,
                                                         String messageId, String userId, String tenantId,
                                                         Instant now) {
        ChatConversationEntity fork = new ChatConversationEntity();
        fork.setId(forkConvId);
        fork.setUserId(userId);
        fork.setTenantId(tenantId != null ? tenantId : "default");
        fork.setTitle(nextForkTitle(userId, tenantId, source));
        fork.setKind(source.getKind());
        fork.setWorkspaceId(source.getWorkspaceId());
        fork.setCheckoutPath(source.getCheckoutPath());
        fork.setKbId(source.getKbId());
        fork.setModelName(source.getModelName());
        fork.setReasoningEffort(source.getReasoningEffort());
        fork.setExecutionPreference(source.getExecutionPreference());
        fork.setForkedFromConvId(source.getId());
        fork.setForkedFromMsgId(messageId);
        fork.setCreatedAt(now);
        fork.setUpdatedAt(now);
        return fork;
    }

    private static Map<String, String> remapIds(List<ChatMessageEntity> prefix) {
        Map<String, String> idMap = new LinkedHashMap<>();
        for (ChatMessageEntity m : prefix) {
            idMap.put(m.getId(), newId());
        }
        return idMap;
    }

    private static ChatMessageEntity copyMessage(ChatMessageEntity source, String newId,
                                                 String forkConvId, Instant now) {
        ChatMessageEntity copy = new ChatMessageEntity();
        copy.setId(newId);
        copy.setConversationId(forkConvId);
        copy.setOriginMsgId(source.getId());
        copy.setSeq(source.getSeq());
        copy.setRole(source.getRole());
        copy.setContent(source.getContent());
        copy.setReasoning(source.getReasoning());
        copy.setSteps(source.getSteps());
        copy.setContentBlocks(source.getContentBlocks());
        copy.setUsageJson(source.getUsageJson());
        copy.setStatus(source.getStatus());
        copy.setIntent(source.getIntent());
        copy.setWorkflowId(source.getWorkflowId());
        copy.setExecutionPlanId(source.getExecutionPlanId());
        copy.setRoutingSkillIds(source.getRoutingSkillIds());
        copy.setRoutingAgentIds(source.getRoutingAgentIds());
        copy.setImageUrlsJson(source.getImageUrlsJson());
        copy.setExecutionPreference(source.getExecutionPreference());
        copy.setResumeCount(source.getResumeCount());
        copy.setCreatedAt(source.getCreatedAt());
        copy.setUpdatedAt(now);
        return copy;
    }

    /**
     * 标题「（N）源标题」递增：源标题为基名，首个分支序号为 1，取同基名已占用序号最大值 + 1；
     * fork 源先剥掉自身「（N）」前缀回归基名，避免「（2）（1）X」式叠加。
     */
    private String nextForkTitle(String userId, String tenantId, ChatConversationEntity source) {
        String base = baseTitle(source);
        int max = 0;
        for (ChatConversationEntity sibling : conversationRepo.findByUserIdAndTenantIdAndTitleStartingWith(
                userId, tenantId, TITLE_QUERY_PREFIX)) {
            Integer n = leadingNumber(sibling.getTitle(), base);
            if (n != null && n > max) {
                max = n;
            }
        }
        String prefix = "（" + (max + 1) + "）";
        if (base.length() > TITLE_MAX_LENGTH - prefix.length()) {
            base = base.substring(0, TITLE_MAX_LENGTH - prefix.length());
        }
        return prefix + base;
    }

    static String baseTitle(ChatConversationEntity source) {
        String title = StringUtils.hasText(source.getTitle()) ? source.getTitle().strip() : DEFAULT_TITLE;
        if (StringUtils.hasText(source.getForkedFromConvId())) {
            Matcher matcher = LEADING_NUMBER.matcher(title);
            if (matcher.matches() && StringUtils.hasText(matcher.group(2))) {
                return matcher.group(2);
            }
        }
        return title;
    }

    /** 标题匹配「（N）基名」时返回 N；序号非法或基名不符返回 null（用户改名后的 fork 不计入递增链） */
    private static Integer leadingNumber(String title, String base) {
        if (title == null) {
            return null;
        }
        Matcher matcher = LEADING_NUMBER.matcher(title.strip());
        if (!matcher.matches() || !base.equals(matcher.group(2).strip())) {
            return null;
        }
        try {
            return Integer.parseInt(matcher.group(1));
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static String newId() {
        return UUID.randomUUID().toString().replace("-", "");
    }
}
