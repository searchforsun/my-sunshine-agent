package com.sunshine.orchestrator.conversation;

import com.sunshine.orchestrator.context.l1.ConversationContextL1Entity;
import com.sunshine.orchestrator.context.l1.ConversationContextL1Store;
import com.sunshine.orchestrator.context.l3.L3IngestService;
import com.sunshine.orchestrator.conversation.entity.ChatMessageEntity;
import com.sunshine.orchestrator.taskboard.TaskBoardEntity;
import com.sunshine.orchestrator.taskboard.TaskBoardRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.util.StringUtils;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * 分叉派生状态继承：L1 压缩点 / L3 body 原文 / task_board 快照，逐块独立执行。
 * 由 {@link ConversationForkService} 在核心物化提交后调用，并在事务方法之外捕获降级为告警。
 */
@Service
@RequiredArgsConstructor
public class ForkStateInheritor {

    private final ConversationContextL1Store l1Store;
    private final L3IngestService l3IngestService;
    private final TaskBoardRepository taskBoardRepo;

    /**
     * L1 继承：id 全量重映射 + 压缩点之前的前缀过滤；far_summary 仅在覆盖消息全部落在前缀内时保留。
     * 独立事务：调用方 {@code fork} 非事务，故本方法为独立提交单元。
     */
    @Transactional
    public void inheritL1(String sourceConvId, String forkConvId, String userId, String tenantId,
                          Map<String, String> idMap) {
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
    }

    /**
     * L3 继承：task 重挂 body 原文（新 msgId + 新 convId），chat 无需处理（body 层已退役）。
     * 只写检索库、不写库表，故不加事务：本方法不会产生数据库提交单元。
     */
    public void inheritL3(String userId, String tenantId, String forkConvId,
                          List<ChatMessageEntity> prefix, Map<String, String> idMap, String kind) {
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
    }

    /**
     * task_board 快照拷贝：message_id 与 conversation_id 一并重映射，供分支看板恢复。
     * 独立事务：调用方 {@code fork} 非事务，故本方法为独立提交单元。
     */
    @Transactional
    public void inheritTaskBoard(String sourceConvId, String forkConvId, String userId, String tenantId,
                                 Map<String, String> idMap) {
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

    private static String newId() {
        return UUID.randomUUID().toString().replace("-", "");
    }
}
