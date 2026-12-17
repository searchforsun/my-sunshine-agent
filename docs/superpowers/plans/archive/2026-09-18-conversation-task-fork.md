# 会话与任务分支（conversation-task-fork）Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** 让 chat 与 task 会话都能在任意 `completed` 消息处一键分叉出新会话，继承消息前缀、派生上下文状态（L1/L3/task_board），task 额外获得独立 git worktree 分支实现文件态隔离。

**Architecture:** 拷贝式物化——把源会话 `seq <= 分叉点` 的消息行复制到新 conversation（新消息 id + `origin_msg_id` 溯源），随后按规则继承 L1 压缩点/mid/far、重挂 L3 body、拷贝 task_board 快照，task 会话再经 `WorkspaceCheckoutService.createWorktree` 建 `fork-{convId前8}` 分支并绑定 checkoutPath。读路径（历史加载/续跑/session_search/侧栏/审计）全部零改动，分支就是普通会话。

**Tech Stack:** Java 21 · Spring Boot · Spring WebFlux（`ReactiveBlocking`）· JPA/Hibernate · MySQL · JUnit 5 + Mockito + AssertJ · Vue3 + Naive UI + Pinia · Python（`scripts/verify_*.py` 验收）

**Spec:** [docs/superpowers/specs/archive/2026-09-18-conversation-task-fork-design.md](../../specs/archive/2026-09-18-conversation-task-fork-design.md)

## Global Constraints

- 库表 SQL SSOT 只有 `docker/mysql/init/11-sunshine-orchestrator.sql`（全量建表语句 + 增量 ALTER 注释），**禁止 Flyway**，禁止在各模块 `resources/db/migration` 放迁移。
- 改 `docs/nacos/*.yaml` 后必须 `python scripts/sync_nacos.py`，并 `python scripts/start.py --restart orchestrator`（后端功能改动后必须重启对应服务）。
- 后端改动完成后跑 `python scripts/start.py --restart orchestrator`（orchestrator 堆 2G，见 `sunshine_lib.py` 的 `JVM_HEAP_BY_SERVICE`）。
- 分支标识列 `forked_from_conv_id` **不加外键**（父会话删除不得影响分支）；`chat_message.conversation_id` 既有 FK `ON DELETE CASCADE` 保持不变。
- 单测与实现同步提交（TDD）；每个 Task 结束编译 + 相关单测全绿。
- 禁止补丁式修改、禁止兜底逻辑：派生状态继承失败仅 `log.warn` 降级（不阻断、不重试）；核心失败（校验不过、worktree 建不出）直接抛 `BizException`。
- 变量/方法英文表意；注释只写「为什么」；禁止代码中硬编码提示词。
- 前端禁止自测业务功能（只写实现 + 给出人工测试步骤）。
- 提交信息用 `feat:` / `test:` / `docs:` 前缀，中文描述。

**依赖顺序**：Task 1 → Task 2 → Task 3 → Task 4 → Task 5 → Task 6 → Task 7。Task 3 依赖 Task 1；Task 4 依赖 Task 1、2、3；Task 5 依赖 Task 4；Task 6、7 依赖 Task 5。

---

## File Structure

| 文件 | 职责 |
|------|------|
| `docker/mysql/init/11-sunshine-orchestrator.sql`（修改） | 新增 `chat_conversation` 两列 + `chat_message.origin_msg_id` 与索引 |
| `orchestrator/.../conversation/entity/ChatConversationEntity.java`（修改） | 承载 `forkedFromConvId` / `forkedFromMsgId` |
| `orchestrator/.../conversation/entity/ChatMessageEntity.java`（修改） | 承载 `originMsgId` |
| `orchestrator/.../conversation/dto/ConversationSummaryDto.java`（修改） | 透出 `forkedFromConvId` 供前端分支标识 |
| `orchestrator/.../context/l3/L3IngestService.java`（修改） | 新增 `ForkBody` 记录 + `ingestForkBatch` 批量重挂 body |
| `orchestrator/.../conversation/ForkBranchResolver.java`（新建） | task 分叉的 worktree 分支创建与源分支解析 |
| `orchestrator/.../conversation/ConversationForkService.java`（新建） | 分叉主流程：消息拷贝 + 会话继承 + L1/L3/task_board + 标题 |
| `orchestrator/.../conversation/repo/ChatConversationRepository.java`（修改） | 标题前缀查询（递增序号） |
| `orchestrator/.../taskboard/TaskBoardRepository.java`（修改） | 按会话查快照（拷贝用） |
| `orchestrator/.../exception/OrchestratorErrorCode.java`（修改） | 新增 `FORK_NOT_ALLOWED` |
| `orchestrator/.../controller/ConversationController.java`（修改） | `POST /conversations/{id}/fork` |
| `bff/.../model/ForkConversationRequest.java`（新建） | BFF 请求体 |
| `bff/.../client/OrchestratorClient.java`（修改） | 透传 fork |
| `bff/.../controller/ConversationController.java`（修改） | `POST /api/conversations/{id}/fork` |
| `docs/nacos/sunshine-orchestrator.yaml`（修改） | `agent.fork.enabled` |
| `sunshine-ui/src/api/conversations.ts`（修改） | `forkConversation` API + `forkedFromConvId` 映射 |
| `sunshine-ui/src/stores/chatStore.ts`（修改） | `forkFromMessage` 动作 |
| `sunshine-ui/src/views/ChatView.vue`（修改） | 分叉按钮 + 分支标签 |
| `scripts/verify_conversation_fork_live.py`（新建） | V1–V7 live 验收 |

---

### Task 1: 数据模型落地（DDL + Entity + DTO）

**Files:**
- Modify: `docker/mysql/init/11-sunshine-orchestrator.sql`（`chat_conversation` 建表块第 5–20 行、`chat_message` 建表块第 22–49 行）
- Modify: `orchestrator/src/main/java/com/sunshine/orchestrator/conversation/entity/ChatConversationEntity.java`
- Modify: `orchestrator/src/main/java/com/sunshine/orchestrator/conversation/entity/ChatMessageEntity.java`
- Modify: `orchestrator/src/main/java/com/sunshine/orchestrator/conversation/dto/ConversationSummaryDto.java`
- Test: `orchestrator/src/test/java/com/sunshine/orchestrator/conversation/ConversationForkDtoTest.java`

**Interfaces:**
- Consumes: 无（基础层）
- Produces: `ChatConversationEntity.getForkedFromConvId()/setForkedFromConvId(String)`、`getForkedFromMsgId()/setForkedFromMsgId(String)`、`ChatMessageEntity.getOriginMsgId()/setOriginMsgId(String)`、`ConversationSummaryDto.forkedFromConvId`（String）

- [ ] **Step 1: 写建表 SQL 变更**

在 `docker/mysql/init/11-sunshine-orchestrator.sql` 的 `chat_conversation` 建表块中，把 `reasoning_effort` 行后补两列（保持续行对齐），并在 `INDEX idx_user_tenant_updated` 前插入索引：

```sql
    reasoning_effort VARCHAR(16) NULL COMMENT '会话思考深度（minimal|low|medium|high；空则用注册表 request_extras 缺省）',
    forked_from_conv_id VARCHAR(64) NULL COMMENT '分叉源会话 id（信息性，无外键；父会话删除不影响分支）',
    forked_from_msg_id  VARCHAR(64) NULL COMMENT '分叉点源消息 id',
    INDEX idx_conv_fork (forked_from_conv_id),
    INDEX idx_user_tenant_updated (user_id, tenant_id, updated_at)
```

在 `chat_message` 建表块中，把 `execution_preference` 行后补一列，并把 `origin_msg_id` 索引插入 `INDEX idx_msg_execution_plan` 之后：

```sql
    execution_preference VARCHAR(32) NULL COMMENT 'user 消息发送时 executionPreference',
    origin_msg_id    VARCHAR(64)  NULL COMMENT '分支拷贝行的源消息 id；本会话原生消息为 NULL',
    UNIQUE KEY uk_conv_seq (conversation_id, seq),
    INDEX idx_conv_created (conversation_id, created_at),
    INDEX idx_msg_execution_plan (execution_plan_id),
    INDEX idx_msg_origin (origin_msg_id),
```

在同文件末尾追加存量库增量注释（与库表 SSOT 同文件，便于运维照抄）：

```sql
-- 增量（存量库）：会话与任务分叉（2026-09-18 conversation-task-fork）
-- ALTER TABLE chat_conversation
--     ADD COLUMN forked_from_conv_id VARCHAR(64) NULL COMMENT '分叉源会话 id（信息性，无外键）',
--     ADD COLUMN forked_from_msg_id  VARCHAR(64) NULL COMMENT '分叉点源消息 id',
--     ADD INDEX idx_conv_fork (forked_from_conv_id);
-- ALTER TABLE chat_message
--     ADD COLUMN origin_msg_id VARCHAR(64) NULL COMMENT '分支拷贝行的源消息 id',
--     ADD INDEX idx_msg_origin (origin_msg_id);
```

- [ ] **Step 2: 写失败的 DTO 测试**

创建 `orchestrator/src/test/java/com/sunshine/orchestrator/conversation/ConversationForkDtoTest.java`：

```java
package com.sunshine.orchestrator.conversation;

import com.sunshine.orchestrator.conversation.dto.ConversationSummaryDto;
import com.sunshine.orchestrator.conversation.entity.ChatConversationEntity;
import com.sunshine.orchestrator.conversation.entity.ChatMessageEntity;
import org.junit.jupiter.api.Test;

import java.time.Instant;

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
    void message_originMsgIdDefaultsToNull() {
        assertThat(new ChatMessageEntity().getOriginMsgId()).isNull();
    }
}
```

- [ ] **Step 3: 运行测试确认失败**

Run: `cd /usr/local/gitproj/my-sunshine-agent && mvn -q -pl orchestrator test -Dtest=ConversationForkDtoTest`
Expected: 编译失败 — `setForkedFromConvId` / `getForkedFromConvId` / `getOriginMsgId` 不存在。

- [ ] **Step 4: 加实体与 DTO 字段**

`ChatConversationEntity.java` 在 `reasoningEffort` 字段后追加：

```java
    /** 分叉源会话 id（信息性，无外键；父会话删除不影响分支） */
    @Column(name = "forked_from_conv_id", length = 64)
    private String forkedFromConvId;

    /** 分叉点源消息 id */
    @Column(name = "forked_from_msg_id", length = 64)
    private String forkedFromMsgId;
```

`ChatMessageEntity.java` 在 `imageUrlsJson` 字段前追加：

```java
    /** 分支拷贝行的源消息 id；本会话原生消息为 NULL */
    @Column(name = "origin_msg_id", length = 64)
    private String originMsgId;
```

`ConversationSummaryDto.java` 在 `checkoutPath` 字段后追加字段，并在 `from(...)` 中补 mapper：

```java
    private String forkedFromConvId;
```

```java
                .checkoutPath(conv.getCheckoutPath())
                .forkedFromConvId(conv.getForkedFromConvId())
                .build();
```

- [ ] **Step 5: 运行测试确认通过**

Run: `mvn -q -pl orchestrator test -Dtest=ConversationForkDtoTest`
Expected: PASS（2 个测试）。

- [ ] **Step 6: 提交**

```bash
git add docker/mysql/init/11-sunshine-orchestrator.sql \
  orchestrator/src/main/java/com/sunshine/orchestrator/conversation/entity/ChatConversationEntity.java \
  orchestrator/src/main/java/com/sunshine/orchestrator/conversation/entity/ChatMessageEntity.java \
  orchestrator/src/main/java/com/sunshine/orchestrator/conversation/dto/ConversationSummaryDto.java \
  orchestrator/src/test/java/com/sunshine/orchestrator/conversation/ConversationForkDtoTest.java
git commit -m "feat(fork): 会话分叉数据模型（fork 溯源列 + origin_msg_id）"
```

---

### Task 2: L3 分叉 body 重挂入口

**Files:**
- Modify: `orchestrator/src/main/java/com/sunshine/orchestrator/context/l3/L3IngestService.java`
- Test: `orchestrator/src/test/java/com/sunshine/orchestrator/context/l3/L3IngestForkBatchTest.java`

**Interfaces:**
- Consumes: `HistoryRagClient.upsert(userId, tenantId, convId, msgId, content, createdAtMs, scene, layer, dedupe)`（既有）
- Produces: `L3IngestService.ingestForkBatch(String userId, String tenantId, String convId, List<L3IngestService.ForkBody> bodies)`；`L3IngestService.ForkBody(String msgId, String content, long createdAtMs, String scene)`（record）

- [ ] **Step 1: 写失败的测试**

创建 `orchestrator/src/test/java/com/sunshine/orchestrator/context/l3/L3IngestForkBatchTest.java`：

```java
package com.sunshine.orchestrator.context.l3;

import com.sunshine.orchestrator.context.ContextProperties;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import reactor.core.publisher.Mono;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class L3IngestForkBatchTest {

    @Mock
    private HistoryRagClient historyRagClient;
    @Mock
    private LLMSemanticExtractor semanticExtractor;

    private L3IngestService service;

    @BeforeEach
    void setUp() {
        ContextProperties props = new ContextProperties();
        service = new L3IngestService(props, historyRagClient, semanticExtractor);
        when(historyRagClient.upsert(any(), any(), any(), any(), any(), anyLong(), any(), any(), anyBoolean()))
                .thenReturn(Mono.empty());
    }

    @Test
    void taskScene_reattachesBodyUnderNewConvAndMsgIds() {
        service.ingestForkBatch("u1", "default", "conv-fork",
                List.of(new L3IngestService.ForkBody("m-new-1", "用户问题", 1000L, "task"),
                        new L3IngestService.ForkBody("m-new-2", "助手回答", 2000L, "task")));

        ArgumentCaptor<String> msgIds = ArgumentCaptor.forClass(String.class);
        verify(historyRagClient, times(2)).upsert(
                any(), any(), any(), msgIds.capture(), any(), anyLong(), any(), any(), anyBoolean());
        assertThat(msgIds.getAllValues()).containsExactly("m-new-1", "m-new-2");
    }

    @Test
    void chatScene_skipsBodyLayer() {
        service.ingestForkBatch("u1", "default", "conv-fork",
                List.of(new L3IngestService.ForkBody("m-new-1", "闲聊", 1000L, "chat")));

        verify(historyRagClient, never()).upsert(
                any(), any(), any(), any(), any(), anyLong(), any(), any(), anyBoolean());
    }

    @Test
    void emptyBodies_isNoop() {
        service.ingestForkBatch("u1", "default", "conv-fork", List.of());

        verify(historyRagClient, never()).upsert(
                any(), any(), any(), any(), any(), anyLong(), any(), any(), anyBoolean());
    }
}
```

- [ ] **Step 2: 运行测试确认失败**

Run: `mvn -q -pl orchestrator test -Dtest=L3IngestForkBatchTest`
Expected: 编译失败 — `ingestForkBatch` / `ForkBody` 不存在。

- [ ] **Step 3: 实现批量重挂**

在 `L3IngestService.java` 的 `flush(String convId)` 方法之前插入：

```java
    /**
     * 分叉拷贝专用：批量重挂 body 原文层（新会话 id + 新 msgId），供分支 session_search scope=session 命中继承历史。
     * chat 场景 body 层 v28 起已退役，直接跳过；语义段由分支后续轮末写路径自然再生。
     */
    public void ingestForkBatch(String userId, String tenantId, String convId, List<ForkBody> bodies) {
        if (!contextProperties.isEnabled() || bodies == null || bodies.isEmpty()) {
            return;
        }
        for (ForkBody body : bodies) {
            if (body == null || "chat".equals(body.scene())) {
                continue;
            }
            upsertBody(userId, tenantId, convId, body.msgId(), body.content(), body.createdAtMs(), body.scene());
        }
    }

    /** 分叉 body 行：新 msgId + 正文 + 时间戳 + 会话 scene（chat|task）。 */
    public record ForkBody(String msgId, String content, long createdAtMs, String scene) {
    }
```

- [ ] **Step 4: 运行测试确认通过**

Run: `mvn -q -pl orchestrator test -Dtest=L3IngestForkBatchTest`
Expected: PASS（3 个测试）。

- [ ] **Step 5: 提交**

```bash
git add orchestrator/src/main/java/com/sunshine/orchestrator/context/l3/L3IngestService.java \
  orchestrator/src/test/java/com/sunshine/orchestrator/context/l3/L3IngestForkBatchTest.java
git commit -m "feat(fork): L3 body 分叉重挂入口（task 场景新 msgId + 新 convId）"
```

---

### Task 3: ForkBranchResolver（task 分支解析）

**Files:**
- Create: `orchestrator/src/main/java/com/sunshine/orchestrator/conversation/ForkBranchResolver.java`
- Test: `orchestrator/src/test/java/com/sunshine/orchestrator/conversation/ForkBranchResolverTest.java`

**Interfaces:**
- Consumes: `WorkspaceCheckoutService.createWorktree(String workspaceId, String userId, String tenantId, String branch, String fromRef)` → `String checkoutId`（既有）；`WorkspaceCheckoutService.listCheckouts(workspaceId, userId, tenantId)` → `List<WorkspaceCheckoutService.CheckoutInfo>`（既有，`CheckoutInfo(checkoutId, branch, path, conversationIds)`）；`OrchestratorErrorCode.FORK_NOT_ALLOWED`（Task 5 添加，**本 Task 先加枚举值**）
- Produces: `ForkBranchResolver.resolve(String workspaceId, String sourceCheckoutPath, String userId, String tenantId, String forkConvId)` → `String`（新会话 checkoutPath，形如 `/workspace/wt-xxxxxxxxxx`）

> 说明：`OrchestratorErrorCode.FORK_NOT_ALLOWED` 被本 Task 与 Task 5 共用，故在本 Task 一并添加枚举值（避免中间态编译失败）。

- [ ] **Step 1: 添加错误码**

在 `OrchestratorErrorCode.java` 的 `CHAT_IMAGE_LIMIT_EXCEEDED` 行后追加：

```java
    CHAT_IMAGE_LIMIT_EXCEEDED(400, "orch_chat_image_limit_exceeded", "每条消息最多携带 4 张图片"),
    FORK_NOT_ALLOWED(400, "orch_fork_not_allowed", "当前消息不可分叉");
```

- [ ] **Step 2: 写失败的测试**

创建 `orchestrator/src/test/java/com/sunshine/orchestrator/conversation/ForkBranchResolverTest.java`：

```java
package com.sunshine.orchestrator.conversation;

import com.sunshine.common.core.exception.BizException;
import com.sunshine.orchestrator.sandbox.WorkspaceCheckoutService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class ForkBranchResolverTest {

    @Mock
    private WorkspaceCheckoutService workspaceCheckoutService;

    @Test
    void resolve_forksFromSourceBranchTip() {
        when(workspaceCheckoutService.listCheckouts("ws1", "u1", "default"))
                .thenReturn(List.of(new WorkspaceCheckoutService.CheckoutInfo(
                        "wt-source", "feature-a", "/workspace/wt-source", List.of())));
        when(workspaceCheckoutService.createWorktree("ws1", "u1", "default", "fork-abcdef12", "feature-a"))
                .thenReturn("wt-forked");

        ForkBranchResolver resolver = new ForkBranchResolver(workspaceCheckoutService);
        String path = resolver.resolve("ws1", "/workspace/wt-source", "u1", "default", "abcdef1234567890");

        assertThat(path).isEqualTo("/workspace/wt-forked");
    }

    @Test
    void resolve_missingSourceCheckout_fallsBackToHead() {
        when(workspaceCheckoutService.listCheckouts("ws1", "u1", "default")).thenReturn(List.of());
        when(workspaceCheckoutService.createWorktree("ws1", "u1", "default", "fork-abcdef12", null))
                .thenReturn("wt-forked");

        ForkBranchResolver resolver = new ForkBranchResolver(workspaceCheckoutService);
        String path = resolver.resolve("ws1", null, "u1", "default", "abcdef1234567890");

        assertThat(path).isEqualTo("/workspace/wt-forked");
    }

    @Test
    void resolve_blankWorkspace_rejected() {
        ForkBranchResolver resolver = new ForkBranchResolver(workspaceCheckoutService);

        assertThatThrownBy(() -> resolver.resolve(" ", "/workspace/wt-source", "u1", "default", "abcdef12"))
                .isInstanceOf(BizException.class);
    }
}
```

- [ ] **Step 3: 运行测试确认失败**

Run: `mvn -q -pl orchestrator test -Dtest=ForkBranchResolverTest`
Expected: 编译失败 — `ForkBranchResolver` 不存在。

- [ ] **Step 4: 实现 resolver**

创建 `orchestrator/src/main/java/com/sunshine/orchestrator/conversation/ForkBranchResolver.java`：

```java
package com.sunshine.orchestrator.conversation;

import com.sunshine.common.core.exception.BizException;
import com.sunshine.orchestrator.exception.OrchestratorErrorCode;
import com.sunshine.orchestrator.sandbox.WorkspaceCheckoutService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;

/**
 * task 分叉的 git 分支解析：新会话绑定独立 worktree（分支名 {PREFIX}{convId 前 8 位}），
 * 从源 checkout 的实时分支 tip 起，未提交改动不随之。
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class ForkBranchResolver {

    private static final String WORKSPACE_ROOT = "/workspace/";
    private static final String BRANCH_PREFIX = "fork-";
    private static final int BRANCH_ID_LENGTH = 8;

    private final WorkspaceCheckoutService workspaceCheckoutService;

    /** 创建分叉 worktree 分支，返回新会话绑定的 checkout 路径。 */
    public String resolve(String workspaceId, String sourceCheckoutPath,
                          String userId, String tenantId, String forkConvId) {
        if (!StringUtils.hasText(workspaceId)) {
            log.warn("[Fork] task 会话缺少 workspaceId，无法建立分支隔离 forkConv={}", forkConvId);
            throw new BizException(OrchestratorErrorCode.FORK_NOT_ALLOWED);
        }
        String branch = BRANCH_PREFIX + forkConvId.substring(0, BRANCH_ID_LENGTH);
        String fromRef = sourceBranch(workspaceId, sourceCheckoutPath, userId, tenantId);
        String checkoutId = workspaceCheckoutService.createWorktree(workspaceId, userId, tenantId, branch, fromRef);
        log.info("[Fork] worktree 分支就绪 workspace={} branch={} from={} checkout={}",
                workspaceId, branch, fromRef, checkoutId);
        return WORKSPACE_ROOT + checkoutId;
    }

    /** 源 checkout 的实时分支名；无 checkout / 分支为空 → null（createWorktree 回退裸库 HEAD）。 */
    private String sourceBranch(String workspaceId, String sourceCheckoutPath, String userId, String tenantId) {
        if (!StringUtils.hasText(sourceCheckoutPath)) {
            return null;
        }
        String sourceCheckoutId = sourceCheckoutPath.startsWith(WORKSPACE_ROOT)
                ? sourceCheckoutPath.substring(WORKSPACE_ROOT.length()).strip()
                : sourceCheckoutPath.strip();
        for (WorkspaceCheckoutService.CheckoutInfo info :
                workspaceCheckoutService.listCheckouts(workspaceId, userId, tenantId)) {
            if (sourceCheckoutId.equals(info.checkoutId()) && StringUtils.hasText(info.branch())) {
                return info.branch();
            }
        }
        return null;
    }
}
```

- [ ] **Step 5: 运行测试确认通过**

Run: `mvn -q -pl orchestrator test -Dtest=ForkBranchResolverTest`
Expected: PASS（3 个测试）。

- [ ] **Step 6: 提交**

```bash
git add orchestrator/src/main/java/com/sunshine/orchestrator/conversation/ForkBranchResolver.java \
  orchestrator/src/main/java/com/sunshine/orchestrator/exception/OrchestratorErrorCode.java \
  orchestrator/src/test/java/com/sunshine/orchestrator/conversation/ForkBranchResolverTest.java
git commit -m "feat(fork): task 分叉 worktree 分支解析器"
```

---

### Task 4: ConversationForkService（分叉主流程）

**Files:**
- Modify: `orchestrator/src/main/java/com/sunshine/orchestrator/conversation/repo/ChatConversationRepository.java`
- Modify: `orchestrator/src/main/java/com/sunshine/orchestrator/taskboard/TaskBoardRepository.java`
- Create: `orchestrator/src/main/java/com/sunshine/orchestrator/conversation/ConversationForkService.java`
- Test: `orchestrator/src/test/java/com/sunshine/orchestrator/conversation/ConversationForkServiceTest.java`

**Interfaces:**
- Consumes: `ConversationService.getOwned(String id, String userId, String tenantId)` → `ChatConversationEntity`（既有）；`ConversationContextL1Store.find/parseMidAnswers/farSummaryOf/parseFarFoldedMsgIds/parseFarSummarizedMsgIds/upsert`（既有）；`L3IngestService.ingestForkBatch` + `ForkBody`（Task 2）；`ForkBranchResolver.resolve`（Task 3）；`MessageBodyText.resolve(ChatMessageEntity)`（既有）
- Produces: `ConversationForkService.fork(String sourceConvId, String messageId, String userId, String tenantId)` → `ChatConversationEntity`（新会话已持久化，`checkoutPath` 已按 kind 绑定）

- [ ] **Step 1: 加仓储查询**

`ChatConversationRepository.java` 在 `findTaskIdsByWorkspace` 之后追加：

```java
    /** 分叉标题递增：同 user + tenant 下标题以指定前缀开头的会话（前缀 = 基名 + 空格） */
    List<ChatConversationEntity> findByUserIdAndTenantIdAndTitleStartingWith(
            String userId, String tenantId, String titlePrefix);
```

`TaskBoardRepository.java` 在 `findFirstByConversationIdOrderByUpdatedAtDesc` 之后追加：

```java
    List<TaskBoardEntity> findByConversationId(String conversationId);
```

（`TaskBoardRepository.java` 需补 `import java.util.List;`。）

- [ ] **Step 2: 写失败的测试**

创建 `orchestrator/src/test/java/com/sunshine/orchestrator/conversation/ConversationForkServiceTest.java`：

```java
package com.sunshine.orchestrator.conversation;

import com.sunshine.common.core.exception.BizException;
import com.sunshine.orchestrator.context.l1.ConversationContextL1Entity;
import com.sunshine.orchestrator.context.l1.ConversationContextL1Store;
import com.sunshine.orchestrator.context.l3.L3IngestService;
import com.sunshine.orchestrator.conversation.entity.ChatConversationEntity;
import com.sunshine.orchestrator.conversation.entity.ChatMessageEntity;
import com.sunshine.orchestrator.conversation.repo.ChatConversationRepository;
import com.sunshine.orchestrator.conversation.repo.ChatMessageRepository;
import com.sunshine.orchestrator.taskboard.TaskBoardEntity;
import com.sunshine.orchestrator.taskboard.TaskBoardRepository;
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
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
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
    private ConversationContextL1Store l1Store;
    @Mock
    private L3IngestService l3IngestService;
    @Mock
    private TaskBoardRepository taskBoardRepo;
    @Mock
    private ForkBranchResolver forkBranchResolver;

    private ConversationForkService service;

    @BeforeEach
    void setUp() {
        service = new ConversationForkService(conversationService, conversationRepo, messageRepo,
                l1Store, l3IngestService, taskBoardRepo, forkBranchResolver);
        ReflectionTestUtils.setField(service, "forkEnabled", true);
        when(conversationRepo.save(any())).thenAnswer(inv -> inv.getArgument(0));
        when(messageRepo.saveAll(any())).thenAnswer(inv -> inv.getArgument(0));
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

    @Test
    void chatFork_copiesPrefixOnly_andRemapsIds() {
        when(conversationService.getOwned(SRC, "u1", "default")).thenReturn(conv("chat"));
        when(messageRepo.findById("m2")).thenReturn(Optional.of(msg("m2", 2, "user", "completed")));
        when(messageRepo.findByConversationIdOrderBySeqAsc(SRC)).thenReturn(
                List.of(msg("m1", 1, "user", "completed"),
                        msg("m2", 2, "assistant", "completed"),
                        msg("m3", 3, "user", "completed")));
        when(conversationRepo.findByUserIdAndTenantIdAndTitleStartingWith("u1", "default", "报销流程 "))
                .thenReturn(List.of());
        when(l1Store.find(SRC)).thenReturn(Optional.empty());

        ChatConversationEntity fork = service.fork(SRC, "m2", "u1", "default");

        assertThat(fork.getKind()).isEqualTo("chat");
        assertThat(fork.getTitle()).isEqualTo("报销流程 2");
        assertThat(fork.getForkedFromConvId()).isEqualTo(SRC);
        assertThat(fork.getForkedFromMsgId()).isEqualTo("m2");
        assertThat(fork.getCheckoutPath()).isNull();

        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<ChatMessageEntity>> captor = ArgumentCaptor.forClass(List.class);
        verify(messageRepo).saveAll(captor.capture());
        List<ChatMessageEntity> copies = captor.getValue();
        assertThat(copies).hasSize(2);
        assertThat(copies).allSatisfy(c -> {
            assertThat(c.getConversationId()).isEqualTo(fork.getId());
            assertThat(c.getId()).isNotIn("m1", "m2");
        });
        assertThat(copies.get(0).getOriginMsgId()).isEqualTo("m1");
        assertThat(copies.get(1).getOriginMsgId()).isEqualTo("m2");
        assertThat(copies.get(0).getSeq()).isEqualTo(1);
        assertThat(copies.get(1).getSeq()).isEqualTo(2);
        verify(forkBranchResolver, never()).resolve(any(), any(), any(), any(), any());
    }

    @Test
    void taskFork_bindsForkWorktree() {
        ChatConversationEntity source = conv("task");
        source.setCheckoutPath("/workspace/wt-source");
        when(conversationService.getOwned(SRC, "u1", "default")).thenReturn(source);
        when(messageRepo.findById("m1")).thenReturn(Optional.of(msg("m1", 1, "user", "completed")));
        when(messageRepo.findByConversationIdOrderBySeqAsc(SRC)).thenReturn(List.of(msg("m1", 1, "user", "completed")));
        when(conversationRepo.findByUserIdAndTenantIdAndTitleStartingWith(anyString(), anyString(), anyString()))
                .thenReturn(List.of());
        when(l1Store.find(SRC)).thenReturn(Optional.empty());
        when(forkBranchResolver.resolve(anyString(), anyString(), anyString(), anyString(), anyString()))
                .thenReturn("/workspace/wt-forked");

        ChatConversationEntity fork = service.fork(SRC, "m1", "u1", "default");

        assertThat(fork.getCheckoutPath()).isEqualTo("/workspace/wt-forked");
        verify(forkBranchResolver).resolve("ws1", "/workspace/wt-source", "u1", "default", fork.getId());
        verify(taskBoardRepo).findByConversationId(SRC);
    }

    @Test
    void l1Inheritance_remapsIdsAndClearsPartialFarSummary() {
        when(conversationService.getOwned(SRC, "u1", "default")).thenReturn(conv("task"));
        when(messageRepo.findById("m2")).thenReturn(Optional.of(msg("m2", 2, "assistant", "completed")));
        when(messageRepo.findByConversationIdOrderBySeqAsc(SRC)).thenReturn(
                List.of(msg("m1", 1, "user", "completed"), msg("m2", 2, "assistant", "completed")));
        when(conversationRepo.findByUserIdAndTenantIdAndTitleStartingWith(anyString(), anyString(), anyString()))
                .thenReturn(List.of());
        ConversationContextL1Entity src = new ConversationContextL1Entity();
        src.setConvId(SRC);
        src.setNearN(2);
        src.setMidN(2);
        when(l1Store.find(SRC)).thenReturn(Optional.of(src));
        when(l1Store.parseMidAnswers(src)).thenReturn(Map.of("m1", "摘要1", "m3", "越界摘要"));
        when(l1Store.parseFarFoldedMsgIds(src)).thenReturn(Set.of("m1", "m3"));
        when(l1Store.parseFarSummarizedMsgIds(src, Set.of("m1", "m3"))).thenReturn(Set.of("m1", "m3"));
        when(l1Store.farSummaryOf(src)).thenReturn("历史摘要");

        service.fork(SRC, "m2", "u1", "default");

        @SuppressWarnings("unchecked")
        ArgumentCaptor<Map<String, String>> midCaptor = ArgumentCaptor.forClass(Map.class);
        @SuppressWarnings("unchecked")
        ArgumentCaptor<Set<String>> foldedCaptor = ArgumentCaptor.forClass(Set.class);
        ArgumentCaptor<String> farCaptor = ArgumentCaptor.forClass(String.class);
        verify(l1Store).upsert(anyString(), anyString(), anyString(), midCaptor.capture(),
                farCaptor.capture(), foldedCaptor.capture(), any(), anyInt(), anyInt());
        assertThat(midCaptor.getValue()).hasSize(1);
        assertThat(midCaptor.getValue().values()).containsExactly("摘要1");
        assertThat(foldedCaptor.getValue()).hasSize(1);
        assertThat(farCaptor.getValue()).isEmpty();
    }

    @Test
    void streamingAnchor_rejected() {
        when(conversationService.getOwned(SRC, "u1", "default")).thenReturn(conv("chat"));
        when(messageRepo.findById("m1")).thenReturn(Optional.of(msg("m1", 1, "assistant", "streaming")));

        assertThatThrownBy(() -> service.fork(SRC, "m1", "u1", "default"))
                .isInstanceOf(BizException.class);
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

    @Test
    void taskBoardSnapshots_areCopiedWithRemappedKeys() {
        when(conversationService.getOwned(SRC, "u1", "default")).thenReturn(conv("task"));
        when(messageRepo.findById("m1")).thenReturn(Optional.of(msg("m1", 1, "assistant", "completed")));
        when(messageRepo.findByConversationIdOrderBySeqAsc(SRC)).thenReturn(List.of(msg("m1", 1, "assistant", "completed")));
        when(conversationRepo.findByUserIdAndTenantIdAndTitleStartingWith(anyString(), anyString(), anyString()))
                .thenReturn(List.of());
        when(l1Store.find(SRC)).thenReturn(Optional.empty());
        when(forkBranchResolver.resolve(any(), any(), any(), any(), any())).thenReturn("/workspace/wt-forked");
        TaskBoardEntity snapshot = new TaskBoardEntity();
        snapshot.setId("tb1");
        snapshot.setMessageId("m1");
        snapshot.setConversationId(SRC);
        snapshot.setTenantId("default");
        snapshot.setUserId("u1");
        snapshot.setRevision(3);
        snapshot.setItemsJson("[{\"text\":\"步骤一\"}]");
        snapshot.setCreatedAt(Instant.now());
        snapshot.setUpdatedAt(Instant.now());
        when(taskBoardRepo.findByConversationId(SRC)).thenReturn(List.of(snapshot));

        ChatConversationEntity fork = service.fork(SRC, "m1", "u1", "default");

        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<TaskBoardEntity>> captor = ArgumentCaptor.forClass(List.class);
        verify(taskBoardRepo).saveAll(captor.capture());
        assertThat(captor.getValue()).hasSize(1);
        TaskBoardEntity copy = captor.getValue().get(0);
        assertThat(copy.getId()).isNotEqualTo("tb1");
        assertThat(copy.getMessageId()).isNotEqualTo("m1");
        assertThat(copy.getConversationId()).isEqualTo(fork.getId());
        assertThat(copy.getItemsJson()).isEqualTo("[{\"text\":\"步骤一\"}]");
        assertThat(copy.getRevision()).isEqualTo(3);
    }
}
```

- [ ] **Step 3: 运行测试确认失败**

Run: `mvn -q -pl orchestrator test -Dtest=ConversationForkServiceTest`
Expected: 编译失败 — `ConversationForkService` 不存在。

- [ ] **Step 4: 实现 ConversationForkService**

创建 `orchestrator/src/main/java/com/sunshine/orchestrator/conversation/ConversationForkService.java`：

```java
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

        inheritL1(sourceConvId, forkConvId, userId, tenantId, idMap);
        inheritL3(userId, tenantId, forkConvId, prefix, idMap, source.getKind());
        inheritTaskBoard(sourceConvId, forkConvId, userId, tenantId, idMap);

        if (TASK_KIND.equals(source.getKind())) {
            String checkoutPath = forkBranchResolver.resolve(
                    source.getWorkspaceId(), source.getCheckoutPath(), userId, tenantId, forkConvId);
            fork.setCheckoutPath(checkoutPath);
            conversationRepo.save(fork);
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
```

- [ ] **Step 5: 运行测试确认通过**

Run: `mvn -q -pl orchestrator test -Dtest=ConversationForkServiceTest`
Expected: PASS（7 个测试）。

- [ ] **Step 6: 全量 orchestrator 单测回归**

Run: `mvn -q -pl orchestrator test`
Expected: 全绿（既有 1440+ 例不得回归）。

- [ ] **Step 7: 提交**

```bash
git add orchestrator/src/main/java/com/sunshine/orchestrator/conversation/ConversationForkService.java \
  orchestrator/src/main/java/com/sunshine/orchestrator/conversation/repo/ChatConversationRepository.java \
  orchestrator/src/main/java/com/sunshine/orchestrator/taskboard/TaskBoardRepository.java \
  orchestrator/src/test/java/com/sunshine/orchestrator/conversation/ConversationForkServiceTest.java
git commit -m "feat(fork): 分叉主流程（消息拷贝 + L1/L3/task_board 继承 + 标题递增）"
```

---

### Task 5: HTTP 入口（orchestrator + BFF + Nacos）

**Files:**
- Modify: `orchestrator/src/main/java/com/sunshine/orchestrator/controller/ConversationController.java`
- Modify: `bff/src/main/java/com/sunshine/bff/model/ForkConversationRequest.java`（新建）
- Modify: `bff/src/main/java/com/sunshine/bff/client/OrchestratorClient.java`
- Modify: `bff/src/main/java/com/sunshine/bff/controller/ConversationController.java`
- Modify: `docs/nacos/sunshine-orchestrator.yaml`
- Test: `orchestrator/src/test/java/com/sunshine/orchestrator/controller/ConversationForkControllerTest.java`

**Interfaces:**
- Consumes: `ConversationForkService.fork(...)`（Task 4）；`ReactiveBlocking.call`（既有）
- Produces: `POST /conversations/{id}/fork`（请求体 `{"messageId": "<msgId>"}`）→ `ConversationSummaryDto`；`POST /api/conversations/{id}/fork`（BFF 同名透传）；Nacos 键 `agent.fork.enabled`

- [ ] **Step 1: Nacos 加开关**

在 `docs/nacos/sunshine-orchestrator.yaml` 的 `agent.resume` 块之后插入：

```yaml
  fork:
    # 会话/任务分叉（spec 2026-09-18-conversation-task-fork）；改后跑 scripts/sync_nacos.py 并重启 orchestrator
    enabled: true
```

- [ ] **Step 2: 写失败的控制器测试**

创建 `orchestrator/src/test/java/com/sunshine/orchestrator/controller/ConversationForkControllerTest.java`：

```java
package com.sunshine.orchestrator.controller;

import com.sunshine.orchestrator.conversation.ConversationForkService;
import com.sunshine.orchestrator.conversation.entity.ChatConversationEntity;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import reactor.test.StepVerifier;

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
        StepVerifier.create(controller.fork("conv-source", Map.of("messageId", "m9"), "u1", "default"))
                .assertNext(dto -> {
                    assertThat(dto.getId()).isEqualTo("conv-fork");
                    assertThat(dto.getForkedFromConvId()).isEqualTo("conv-source");
                })
                .verifyComplete();
    }
}
```

- [ ] **Step 3: 运行测试确认失败**

Run: `mvn -q -pl orchestrator test -Dtest=ConversationForkControllerTest`
Expected: 编译失败 — `ConversationController` 构造器参数不符 / 无 `fork` 方法。

- [ ] **Step 4: 实现 orchestrator 控制器**

`ConversationController.java`：把类头改为两依赖：

```java
    private final ConversationService conversationService;
    private final ConversationForkService conversationForkService;
```

在 `updateCheckout` 方法之后插入：

```java
    @PostMapping("/conversations/{id}/fork")
    public Mono<ConversationSummaryDto> fork(
            @PathVariable("id") String id,
            @RequestBody(required = false) java.util.Map<String, Object> body,
            @RequestHeader("x-user-id") String userId,
            @RequestHeader(value = "x-tenant-id", defaultValue = "default") String tenantId) {
        String messageId = body != null ? (String) body.get("messageId") : null;
        return ReactiveBlocking.call(() -> ConversationSummaryDto.from(
                conversationForkService.fork(id, messageId, userId, tenantId)));
    }
```

- [ ] **Step 5: 运行测试确认通过**

Run: `mvn -q -pl orchestrator test -Dtest=ConversationForkControllerTest`
Expected: PASS。

- [ ] **Step 6: BFF 请求体 + 透传**

创建 `bff/src/main/java/com/sunshine/bff/model/ForkConversationRequest.java`：

```java
package com.sunshine.bff.model;

import lombok.Data;

@Data
public class ForkConversationRequest {
    /** 分叉点消息 id（必须属该会话且 status=completed） */
    private String messageId;
}
```

`OrchestratorClient.java` 在 `updateConversationCheckout` 之后插入：

```java
    public Mono<Map<String, Object>> forkConversation(
            String id, ForkConversationRequest body, String userId, String tenantId) {
        return webClient.post()
                .uri("/conversations/{id}/fork", id)
                .header("x-user-id", userId)
                .header("x-tenant-id", tenantId)
                .contentType(MediaType.APPLICATION_JSON)
                .bodyValue(body)
                .retrieve()
                .onStatus(HttpStatusCode::is4xxClientError, this::toStatusException)
                .bodyToMono(new ParameterizedTypeReference<Map<String, Object>>() {});
    }
```

（补 `import com.sunshine.bff.model.ForkConversationRequest;`。）

`bff/.../controller/ConversationController.java` 在 `updateCheckout` 之后插入：

```java
    @PostMapping("/api/conversations/{id}/fork")
    public Mono<Map<String, Object>> fork(
            @PathVariable String id,
            @RequestBody ForkConversationRequest body,
            @RequestHeader("x-user-id") String userId,
            @RequestHeader(value = "x-tenant-id", defaultValue = "default") String tenantId) {
        return client.forkConversation(id, body, userId, tenantId);
    }
```

（补 `import com.sunshine.bff.model.ForkConversationRequest;`。）

- [ ] **Step 7: 同步 Nacos 并重启对应服务**

```bash
python scripts/sync_nacos.py
python scripts/start.py --restart orchestrator
python scripts/start.py --restart bff
```

Expected: `sync_nacos.py` 无报错；两服务启动日志正常。

- [ ] **Step 8: 冒烟验证接口可达（curl）**

```bash
curl -sS -X POST "http://localhost:8000/api/conversations/<源会话id>/fork" \
  -H "Content-Type: application/json" -H "x-user-id: <用户id>" -H "x-tenant-id: default" \
  -d '{"messageId":"<已完成消息id>"}'
```

Expected: 200 且响应含 `id`、`forkedFromConvId`；对 `streaming` 消息则 400 `orch_fork_not_allowed`。

- [ ] **Step 9: 提交**

```bash
git add orchestrator/src/main/java/com/sunshine/orchestrator/controller/ConversationController.java \
  orchestrator/src/test/java/com/sunshine/orchestrator/controller/ConversationForkControllerTest.java \
  bff/src/main/java/com/sunshine/bff/model/ForkConversationRequest.java \
  bff/src/main/java/com/sunshine/bff/client/OrchestratorClient.java \
  bff/src/main/java/com/sunshine/bff/controller/ConversationController.java \
  docs/nacos/sunshine-orchestrator.yaml
git commit -m "feat(fork): 分叉 HTTP 入口（orchestrator + BFF 透传 + Nacos 开关）"
```

---

### Task 6: 前端分叉入口与分支标识

**Files:**
- Modify: `sunshine-ui/src/api/conversations.ts`
- Modify: `sunshine-ui/src/stores/chatStore.ts`
- Modify: `sunshine-ui/src/views/ChatView.vue`

**Interfaces:**
- Consumes: `POST /api/conversations/{id}/fork`（Task 5）；`chatStore.ensureConversation(id)` / `switchTo(id)`（既有）
- Produces: `forkConversation(conversationId: string, messageId: string): Promise<ConversationSummary>`；`chatStore.forkFromMessage(sourceConvId: string, messageId: string): Promise<string>`（返回新会话 id）

- [ ] **Step 1: API 层加映射与调用**

`sunshine-ui/src/api/conversations.ts`：在 `ConversationSummary` 接口的 `checkoutPath` 后加字段：

```ts
  forkedFromConvId?: string | null
```

在 `mapSummary` 的返回对象 `checkoutPath: ...` 行后加：

```ts
    forkedFromConvId: typeof raw.forkedFromConvId === 'string' ? raw.forkedFromConvId : null,
```

在 `updateConversationCheckout` 函数之后加：

```ts
/** 从指定已完成消息分叉出新会话（后端拷贝前缀消息 + 继承上下文派生状态） */
export async function forkConversation(
  id: string,
  messageId: string,
): Promise<ConversationSummary> {
  if (!isValidConversationId(id)) {
    throw new ApiError('数据加载失败，请刷新重试', { kind: 'unknown' })
  }
  const res = await fetch(`${API_BASE()}/api/conversations/${id}/fork`, {
    method: 'POST',
    headers: apiHeaders(),
    body: JSON.stringify({ messageId }),
  })
  return mapSummary(unwrapObject(await parseBffPayload(res)))
}
```

- [ ] **Step 2: store 加类型字段与动作**

`sunshine-ui/src/stores/chatStore.ts`：

1. 在 `export interface Conversation` 的 `checkoutPath?: string | null` 后加字段：

```ts
  forkedFromConvId?: string | null
```

2. 在 import 列表中把 `forkConversation` 加入 `'../api/conversations'` 的导入：

```ts
  updateConversationCheckout,
  forkConversation,
  isValidConversationId,
```

3. 在 `create` 内构造 `conv` 的 `checkoutPath: created.checkoutPath ?? params?.checkoutPath ?? null,` 之后加：

```ts
        forkedFromConvId: created.forkedFromConvId ?? null,
```

4. 在 `ensureConversation` 内构造会话对象的 `checkoutPath: detail.checkoutPath ?? null,` 之后加：

```ts
          forkedFromConvId: detail.forkedFromConvId ?? null,
```

5. 在 `switchTo` 函数之后加：

```ts
  /** 从源会话某条已完成消息分叉，成功后切入新会话并返回其 id */
  async function forkFromMessage(sourceConvId: string, messageId: string): Promise<string> {
    const created = await forkConversation(sourceConvId, messageId)
    await ensureConversation(created.id)
    await switchTo(created.id)
    return created.id
  }
```

6. 在 `return { ... }` 的导出列表中，`switchTo, ensureConversation,` 后加 `forkFromMessage,`。

- [ ] **Step 3: ChatView 加判定与处理函数**

`sunshine-ui/src/views/ChatView.vue`：在 `canCopyAssistant` 函数之后加：

```ts
/** 分叉入口：仅已完成、正文非空的消息（streaming 行内容不完整，不可作分叉点） */
function canForkMessage(msg: { status?: string }, idx: number): boolean {
  if (msg.status !== 'completed') return false
  const convId = chatStore.currentId
  if (!convId) return false
  return idx >= 0
}

async function handleForkMessage(msg: ChatMessage): Promise<void> {
  const convId = chatStore.currentId
  if (!convId || !msg.id) return
  try {
    const newId = await chatStore.forkFromMessage(convId, msg.id)
    message.success('已创建分叉会话')
    void newId
  } catch (e) {
    message.error('分叉失败，请稍后重试')
    console.warn('[ChatView] fork 失败', e)
  }
}
```

（若该文件未引入 `message`，从 `naive-ui` 补 `import { message } from 'naive-ui'`；若已引入则复用。）

- [ ] **Step 4: 模板加按钮与分支标识**

在模板中 `.msg-copy-bar` 内，复制按钮之后插入分叉按钮：

```vue
                <button
                  v-if="canForkMessage(msg, idx)"
                  type="button"
                  class="msg-copy-btn smd-toolbtn"
                  title="从此处分叉"
                  @click="handleForkMessage(msg)"
                >
                  <ForkIcon />
                </button>
```

在同目录 `sunshine-ui/src/components/icons/` 新建 `ForkIcon.vue`：

```vue
<template>
  <svg width="14" height="14" viewBox="0 0 16 16" fill="none" aria-hidden="true">
    <path d="M4 2v5.5A2.5 2.5 0 0 0 6.5 10H12" stroke="currentColor" stroke-width="1.4"
      stroke-linecap="round" />
    <path d="M12 2v5.5A2.5 2.5 0 0 1 9.5 10H4" stroke="currentColor" stroke-width="1.4"
      stroke-linecap="round" />
    <circle cx="4" cy="2" r="1.6" fill="currentColor" />
    <circle cx="12" cy="2" r="1.6" fill="currentColor" />
  </svg>
</template>
```

并按该文件的导入风格引入 `ForkIcon`（`import ForkIcon from '../components/icons/ForkIcon.vue'`，路径按实际目录调整）。

在会话头部标题区域，`chatStore.current?.forkedFromConvId` 非空时展示分支标签（`class="chat-fork-tag"`，样式加在同文件 `<style>` 内，沿用 `--sun-border` 边框分区，禁止灰底）：

```vue
        <span v-if="chatStore.current?.forkedFromConvId" class="chat-fork-tag">分叉</span>
```

- [ ] **Step 5: 类型检查与单测**

Run: `cd sunshine-ui && npx vue-tsc --noEmit && npm run test:unit`
Expected: 类型检查通过、既有 322 单测全绿。

- [ ] **Step 6: 人工测试步骤（不自测业务功能）**

1. 起前端 `python scripts/start.py --restart`（或 `cd sunshine-ui && npm run dev`），登录后进入任一 chat 会话。
2. 发 2 轮消息 → hover 第 1 条 assistant → 点「分叉」→ 应提示「已创建分叉会话」，界面切入新会话，标题为「<源标题> 2」。
3. 新会话历史应只到分叉点；再发一条依赖上文的问题，回答应体现继承上下文。
4. 侧栏应同时存在源会话与分叉会话；分叉会话头部显示「分叉」标签。
5. 源会话继续发消息，分叉会话历史不受影响（反向亦然）。
6. 再次对源会话分叉 → 标题递增为「<源标题> 3」。
7. task 会话内跑一次含脚本执行的轮次并提交文件 → 分叉 → 打开工作区抽屉，新会话 checkout 应为新分支，含已提交文件；在分叉内改动不回写源 checkout。
8. 对 streaming 中的最后一条消息，hover 不应出现分叉按钮；直接调接口应返回 400。

- [ ] **Step 7: 提交**

```bash
git add sunshine-ui/src/api/conversations.ts sunshine-ui/src/stores/chatStore.ts \
  sunshine-ui/src/views/ChatView.vue sunshine-ui/src/components/icons/ForkIcon.vue
git commit -m "feat(fork): 前端分叉入口与分支标识"
```

---

### Task 7: live 验收脚本与文档同步

**Files:**
- Create: `scripts/verify_conversation_fork_live.py`
- Modify: `CLAUDE.md`（顶部进度行）
- Modify: `docs/implementation-plan.md`
- Move: `docs/superpowers/specs/2026-09-18-conversation-task-fork-design.md` → `docs/superpowers/specs/archive/`

**Interfaces:**
- Consumes: Task 5 的 `POST /api/conversations/{id}/fork`；既有 `scripts/sunshine_lib.py` 中的 HTTP/登录辅助
- Produces: V1–V7 验收输出（每项 PASS/FAIL + 明细），退出码非 0 表示存在 FAIL

- [ ] **Step 1: 参照既有验收脚本结构**

Run: `sed -n '1,60p' scripts/verify_pro_todo_export_live.py`
Expected: 看清公共辅助（登录、`x-user-id` 注入、SSE 采集、断言与汇总）的既有约定，V1–V7 复用同款。

- [ ] **Step 2: 编写验收脚本**

验收脚本位于 `scripts/verify_conversation_fork_live.py`：V1–V7 场景清单、人工步骤与用法见脚本 docstring，
验收契约见 [spec §8](../../specs/archive/2026-09-18-conversation-task-fork-design.md#8-验收scriptsverify_conversation_fork_livepy)。

- [ ] **Step 3: 文档同步**

- `CLAUDE.md` 顶部进度行追加：`**会话/任务分支（conversation-task-fork）✅**——任意 completed 消息处分叉；拷贝式物化（消息前缀 + L1/L3/task_board 继承）；task 建 `fork-*` worktree 分支隔离；[spec](docs/superpowers/specs/archive/2026-09-18-conversation-task-fork-design.md)`。
- `docs/implementation-plan.md` 对应阶段下补该项与状态 `✅`。
- `docs/superpowers/specs/archive/2026-09-18-conversation-task-fork-design.md`：状态行改为 `✅ 已实现`。

- [ ] **Step 4: 提交**

```bash
git add scripts/verify_conversation_fork_live.py CLAUDE.md docs/implementation-plan.md \
  docs/superpowers/specs/archive/2026-09-18-conversation-task-fork-design.md
git commit -m "docs(fork): 分叉验收脚本与文档归档"
```

---

## 验收覆盖对照（spec → task）

| Spec 章节 | 落地 Task |
|-----------|-----------|
| §3.1/§3.2/§3.3 数据模型 | Task 1 |
| §4.1 入口与校验 | Task 3（resolver 校验）、Task 4（锚点/开关校验）、Task 5（HTTP） |
| §4.2 主流程 | Task 4 |
| §4.3 L1 继承 | Task 4 |
| §4.4 L3 body 重挂 | Task 2、Task 4 |
| §4.5 task_board 拷贝 | Task 4 |
| §4.6 worktree 分支 | Task 3、Task 4 |
| §5 继承矩阵 | Task 1、2、4 |
| §6.1 Nacos / §6.2 BFF | Task 5 |
| §7 前端 | Task 6 |
| §8 验收 V1–V7 | Task 7 |
