package com.sunshine.orchestrator.conversation;

import com.sunshine.common.core.exception.BizException;
import com.sunshine.orchestrator.context.l1.ConversationContextL1Entity;
import com.sunshine.orchestrator.context.l1.ConversationContextL1Store;
import com.sunshine.orchestrator.context.l3.L3IngestService;
import com.sunshine.orchestrator.conversation.entity.ChatConversationEntity;
import com.sunshine.orchestrator.conversation.entity.ChatMessageEntity;
import com.sunshine.orchestrator.conversation.repo.ChatConversationRepository;
import com.sunshine.orchestrator.conversation.repo.ChatMessageRepository;
import com.sunshine.orchestrator.exception.OrchestratorErrorCode;
import com.sunshine.orchestrator.taskboard.TaskBoardEntity;
import com.sunshine.orchestrator.taskboard.TaskBoardRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.util.StringUtils;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 会话/任务分叉：拷贝式物化——截断复制消息行到新 conversation，派生状态按规则重映射继承；
 * task 额外建独立 worktree 分支（{@link ForkBranchResolver}）。读路径零改动（分支即普通会话）。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class ConversationForkService {

    private static final Pattern TRAILING_NUMBER = Pattern.compile("^(.*) (\\d+)$");
    private static final int TITLE_MAX_LENGTH = 128;
    private static final String DEFAULT_TITLE = "新对话";
    private static final String TASK_KIND = "task";

    private final ConversationService conversationService;
    private final ChatConversationRepository conversationRepo;
    private final ChatMessageRepository messageRepo;
    private final ConversationContextL1Store l1Store;
    private final L3IngestService l3IngestService;
    private final TaskBoardRepository taskBoardRepo;
    private final ForkBranchResolver forkBranchResolver;

    @Value("${agent.fork.enabled:true}")
    private boolean forkEnabled;

    @Transactional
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

        ChatConversationEntity fork = buildForkConversation(source, forkConvId, messageId, userId, tenantId, now);
        conversationRepo.save(fork);
        messageRepo.saveAll(copies);

        if (TASK_KIND.equals(source.getKind())) {
            String checkoutPath = forkBranchResolver.resolve(
                    source.getWorkspaceId(), source.getCheckoutPath(), userId, tenantId, forkConvId);
            fork.setCheckoutPath(checkoutPath);
            conversationRepo.save(fork);
        }

        scheduleDerivedInheritance(source, prefix, idMap, forkConvId, userId, tenantId);
        log.info("[Fork] {} -> {} anchor={} messages={} kind={}",
                sourceConvId, forkConvId, messageId, copies.size(), source.getKind());
        return fork;
    }

    /**
     * 派生状态继承（L1 / L3 / task_board）注册为核心事务提交后执行，不参与核心事务：
     * 派生写库失败不得把核心事务标记为 rollback-only（否则 commit 抛 UnexpectedRollbackException
     * 会让整个分叉失败），且 L3 的阻塞检索调用不再占用数据库事务。
     * 无事务同步时（本方法被直接调用）同步执行，继承语义一致。
     */
    private void scheduleDerivedInheritance(ChatConversationEntity source, List<ChatMessageEntity> prefix,
                                            Map<String, String> idMap, String forkConvId,
                                            String userId, String tenantId) {
        Runnable inheritance = () -> {
            inheritL1(source.getId(), forkConvId, userId, tenantId, idMap);
            inheritL3(userId, tenantId, forkConvId, prefix, idMap, source.getKind());
            inheritTaskBoard(source.getId(), forkConvId, userId, tenantId, idMap);
        };
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    inheritance.run();
                }
            });
            return;
        }
        inheritance.run();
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

    /** L1 继承：id 全量重映射 + 压缩点之前的前缀过滤；far_summary 仅在覆盖消息全部落在前缀内时保留。 */
    private void inheritL1(String sourceConvId, String forkConvId, String userId, String tenantId,
                           Map<String, String> idMap) {
        try {
            ConversationContextL1Entity src = l1Store.find(sourceConvId).orElse(null);
            if (src == null) {
                return;
            }
            Map<String, String> midAnswers = new LinkedHashMap<>();
            l1Store.parseMidAnswers(src).forEach((oldId, answer) -> {
                String newId = idMap.get(oldId);
                if (newId != null) {
                    midAnswers.put(newId, answer);
                }
            });
            Set<String> folded = remap(l1Store.parseFarFoldedMsgIds(src), idMap);
            Set<String> summarizedRaw = l1Store.parseFarSummarizedMsgIds(src, l1Store.parseFarFoldedMsgIds(src));
            Set<String> summarized = remap(summarizedRaw, idMap);
            // 摘要描述了不在分支内的消息时整体置空：保留会导致分支 Folded 边界语义错位
            String farSummary = summarized.size() == summarizedRaw.size() ? l1Store.farSummaryOf(src) : "";
            l1Store.upsert(userId, tenantId, forkConvId, midAnswers, farSummary, folded, summarized,
                    src.getNearN(), src.getMidN());
        } catch (Exception e) {
            log.warn("[Fork] L1 继承失败 {} -> {}: {}", sourceConvId, forkConvId, e.getMessage());
        }
    }

    private static Set<String> remap(Set<String> ids, Map<String, String> idMap) {
        LinkedHashSet<String> out = new LinkedHashSet<>();
        for (String id : ids) {
            String mapped = idMap.get(id);
            if (mapped != null) {
                out.add(mapped);
            }
        }
        return out;
    }

    /** L3 继承：task 重挂 body 原文（新 msgId + 新 convId），chat 无需处理（body 层已退役）。 */
    private void inheritL3(String userId, String tenantId, String forkConvId,
                           List<ChatMessageEntity> prefix, Map<String, String> idMap, String kind) {
        try {
            List<L3IngestService.ForkBody> bodies = new ArrayList<>();
            for (ChatMessageEntity m : prefix) {
                String body = MessageBodyText.resolve(m);
                if (!StringUtils.hasText(body)) {
                    continue;
                }
                bodies.add(new L3IngestService.ForkBody(
                        idMap.get(m.getId()), body, m.getCreatedAt().toEpochMilli(), kind));
            }
            l3IngestService.ingestForkBatch(userId, tenantId, forkConvId, bodies);
        } catch (Exception e) {
            log.warn("[Fork] L3 重挂失败 conv={}: {}", forkConvId, e.getMessage());
        }
    }

    /** task_board 快照拷贝：message_id 与 conversation_id 一并重映射，供分支看板恢复。 */
    private void inheritTaskBoard(String sourceConvId, String forkConvId, String userId, String tenantId,
                                  Map<String, String> idMap) {
        try {
            List<TaskBoardEntity> snapshots = taskBoardRepo.findByConversationId(sourceConvId);
            if (snapshots.isEmpty()) {
                return;
            }
            List<TaskBoardEntity> copies = new ArrayList<>();
            for (TaskBoardEntity s : snapshots) {
                String newMsgId = idMap.get(s.getMessageId());
                if (newMsgId == null) {
                    continue;
                }
                TaskBoardEntity copy = new TaskBoardEntity();
                copy.setId(newId());
                copy.setMessageId(newMsgId);
                copy.setConversationId(forkConvId);
                copy.setTenantId(tenantId != null ? tenantId : "default");
                copy.setUserId(userId);
                copy.setRevision(s.getRevision());
                copy.setItemsJson(s.getItemsJson());
                copy.setCreatedAt(s.getCreatedAt());
                copy.setUpdatedAt(s.getUpdatedAt());
                copies.add(copy);
            }
            if (!copies.isEmpty()) {
                taskBoardRepo.saveAll(copies);
            }
        } catch (Exception e) {
            log.warn("[Fork] task_board 继承失败 {} -> {}: {}", sourceConvId, forkConvId, e.getMessage());
        }
    }

    /** 标题递增：源标题为基名，取同基名已占用序号最大值 + 1；fork 源先回归基名避免「X 2 2」叠加。 */
    private String nextForkTitle(String userId, String tenantId, ChatConversationEntity source) {
        String base = baseTitle(source);
        int max = 1;
        for (ChatConversationEntity sibling : conversationRepo.findByUserIdAndTenantIdAndTitleStartingWith(
                userId, tenantId, base + " ")) {
            Integer n = trailingNumber(sibling.getTitle(), base);
            if (n != null && n > max) {
                max = n;
            }
        }
        String suffix = " " + (max + 1);
        if (base.length() > TITLE_MAX_LENGTH - suffix.length()) {
            base = base.substring(0, TITLE_MAX_LENGTH - suffix.length());
        }
        return base + suffix;
    }

    static String baseTitle(ChatConversationEntity source) {
        String title = StringUtils.hasText(source.getTitle()) ? source.getTitle().strip() : DEFAULT_TITLE;
        if (StringUtils.hasText(source.getForkedFromConvId())) {
            Matcher matcher = TRAILING_NUMBER.matcher(title);
            if (matcher.matches()) {
                return matcher.group(1);
            }
        }
        return title;
    }

    private static Integer trailingNumber(String title, String base) {
        if (title == null) {
            return null;
        }
        Matcher matcher = TRAILING_NUMBER.matcher(title.strip());
        if (!matcher.matches() || !base.equals(matcher.group(1))) {
            return null;
        }
        try {
            return Integer.parseInt(matcher.group(2));
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static String newId() {
        return UUID.randomUUID().toString().replace("-", "");
    }
}
