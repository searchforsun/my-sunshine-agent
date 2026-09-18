# 会话与任务分支（conversation-task-fork）

> **状态**：🟢 已实现（代码 + 单测）· live 验收待执行 · **v1.0（2026-09-18）**
> **前置**：[unified-context-compression §5.5/§7.4/§8.2](./2026-07-31-unified-context-compression-design.md)（L1 压缩点/L2/L3 语义）· [task-list-memory M0–M3](./archive/2026-08-14-task-list-memory-unification-design.md)（session_search/task_board）· [planner-executor rebuild](./archive/2026-08-05-planner-executor-rebuild-design.md)
> **一句话**：在任意已完成消息处「分叉」出新会话——**拷贝式物化**（截断复制消息行 + 派生状态重映射），chat 与 task 同套机制；task 额外联动 git worktree 新分支实现文件态隔离。模型上下文本就从 `chat_message` 回放组装，fork 后读路径**零改动**。

---

## 1. 背景与目标

### 1.1 背景

- 模型上下文 SSOT 是 MySQL `chat_message`（`(conversation_id, seq)` 唯一有序），每轮由 `ConversationService.loadHistory` → `ContextAssembler.assemble` 回放组装；**不存在内存态会话**，因此「任意轮次分叉」本质是「取一个 seq 前缀重建上下文」。
- ReAct 运行时 checkpoint（Redis AgentState，TTL 7d）仅服务**中断续跑**，按 `(userId, assistantMessageId)` 键控；分叉分支首轮是全新 ReAct 会话，不依赖 checkpoint。
- task 会话绑定 workspace + checkoutPath；`WorkspaceCheckoutService` 已具备按分支懒创建 git worktree 的能力（`ensureCheckout` / `createWorktree(workspaceId, userId, tenantId, branch, fromRef)`），文件态隔离机制现成。

### 1.2 目标

| # | 目标 |
|---|------|
| G1 | chat 会话：任意已完成消息处一键分叉，新会话继承截断前缀（正文/reasoning/steps/contentBlocks/usage），上下文无缝衔接 |
| G2 | task 会话：同套消息继承 + **独立 git worktree 分支**，文件改动与源会话隔离 |
| G3 | L1（压缩点/mid/far）、L3（向量材料）、task_board 审计按规则继承，分支后续演进互不干扰 |
| G4 | 读路径（历史加载/续跑/session_search/侧栏/审计）**零改动**——分支是普通会话 |

### 1.3 非目标

- ❌ 同会话内消息树（ChatGPT 式 tree）——见 §2.1 取舍。
- ❌ 跨会话合并、分支 diff 可视化（后续可选）。
- ❌ 继承源 worktree **未提交**改动——分支只继承已提交状态（HEAD）。
- ❌ 运行中（STREAMING）消息处分叉。

---

## 2. 总体设计

### 2.1 核心取舍：拷贝式物化（新 conversation），不做消息树 / 不做 lineage 引用

| 方案 | 结论 | 依据 |
|------|------|------|
| **A. 拷贝式物化**（本方案） | ✅ | 复制 `seq <= fork点` 的消息行到新 conversation，读路径全部走既有 `findByConversationIdOrderBySeqAsc`，**零回归风险**；msgId 重映射一次完成后，L1/L3/task_board 独立演进 |
| B. 同会话消息树 | ❌ | 需将 `uk_conv_seq` 唯一键改树模型，侵入所有读侧（历史加载、审计、usage、session_search 过滤面、分页游标），改动面大一个量级 |
| C. lineage 引用（不拷贝，fork 会话指回父会话前缀） | ❌ | 读路径需递归拼接；父会话删除级联（FK `ON DELETE CASCADE`）会掏空分支历史，被迫禁止删父或延迟物化，复杂度反超 A |

拷贝成本：O(fork 点前消息数) 行插入，一次性、有界、低频，可接受。

### 2.2 分叉语义

- **分叉点**：任一 `status=completed` 的消息（user 或 assistant）。新会话复制源会话 `seq <= 分叉点.seq` 的全部消息（含分叉点消息本身）。
- **新会话**：新 convId；`title = 源标题递增`（规则见下）；`kind`/`workspaceId`/`modelName`/`reasoningEffort`/`kbId`/`executionPreference` 全量继承。
- **标题递增规则**（对齐文件副本惯例：源与各分支在侧栏/搜索天然可区分，首个分支即「源标题 2」）：
  - 基名 = 源标题；若源会话本身为 fork（`forkedFromConvId` 非空）且标题匹配 `^(.*) (\d+)$`，基名取捕获组（回归同根分支树命名，避免「X 2 2」式叠加；用户改过名的 fork 标题不匹配模式，则整名为基名）；
  - 序号 n = 同 user + tenant 下标题为「基名 N」的最大已占用 N + 1；
  - 基名拼接后总长上限 128（含序号），超出先截断基名再拼序号。实现：`ChatConversationRepository` 新增 user + tenant + 标题前缀查询，在非事务的构造阶段（`buildForkConversation`）计算。
- **seq 保留原值**（不重排 1..N）：分叉点前后 seq 在两个会话中可直接对照，分页游标（`beforeSeq`）天然兼容间隙。
- **消息 id 全部新生成**，新增 `origin_msg_id` 列保留源消息 id 作溯源。

---

## 3. 数据模型变更

> 库表 SQL SSOT：`docker/mysql/init/11-sunshine-orchestrator.sql` 同步更新（全量建表语句）；存量库执行增量 ALTER。禁止 Flyway。

### 3.1 `chat_conversation` 新增列

```sql
ALTER TABLE chat_conversation
    ADD COLUMN forked_from_conv_id VARCHAR(64) NULL COMMENT '分叉源会话 id（信息性，无外键；父会话删除不影响分支）',
    ADD COLUMN forked_from_msg_id  VARCHAR(64) NULL COMMENT '分叉点源消息 id',
    ADD INDEX idx_conv_fork (forked_from_conv_id);
```

### 3.2 `chat_message` 新增列

```sql
ALTER TABLE chat_message
    ADD COLUMN origin_msg_id VARCHAR(64) NULL COMMENT '分支拷贝行的源消息 id；本会话原生消息为 NULL',
    ADD INDEX idx_msg_origin (origin_msg_id);
```

### 3.3 实体与 DTO

- `ChatConversationEntity`：`forkedFromConvId` / `forkedFromMsgId`。
- `ChatMessageEntity`：`originMsgId`。
- `ConversationSummaryDto` / `ConversationDetailDto`：透出 `forkedFromConvId`（前端「分叉」标识）。

---

## 4. 分叉流程（`ConversationForkService`）

### 4.1 入口与校验

```
POST /conversations/{id}/fork        （ConversationController，ReactiveBlocking.call）
{ "messageId": "<分叉点消息 id>" }
→ 200 ConversationSummaryDto（新会话，含 fork 元数据）
→ 400 FORK_NOT_ALLOWED（messageId 缺失/空白/非字符串 / 消息不存在 / status != completed / 不属于该会话 / 开关关闭）
```

校验链：Controller 先要求 messageId 为非空白字符串（失败→400 `orch_fork_not_allowed`）→ service 依次判 Nacos `agent.fork.enabled`（关→400）、`getOwned` 会话归属（失败→404 `orch_conversation_not_found`）、`requireAnchor` 消息 ∈ 会话且 `status == completed`（失败→400）。

### 4.2 主流程（事务外构造 → 核心物化单事务 → 派生继承逐块降级）

```
ConversationForkService.fork（非事务，事务外构造）：
1. 读源消息 seq <= fork点.seq（orderBySeqAsc 截断）→ 构建 oldId → newId 映射

核心物化（ForkMaterializer，单事务一次提交）：
2. 插入新 conversation 行（§2.2 继承字段 + fork 元数据）
3. 批量插入消息拷贝行：新 UUID id、seq 原值、origin_msg_id = 源 id，
   content/reasoning/steps/content_blocks/usage_json/routing_*/execution_preference 原样复制
4. task 会话：创建 worktree 分支并绑定 checkoutPath（§4.6）
```

会话行 + 消息拷贝 + task checkoutPath 绑定原子一致；任一步失败（DB 错误 / worktree 建不出）分叉整体失败。

派生状态继承在核心物化提交**之后**逐块执行（`ForkStateInheritor`）：
- L1 派生行（§4.3）——`@Transactional`，独立提交
- L3 body 批量重挂（§4.4）——只写检索索引，无 DB 事务
- task_board 快照拷贝（§4.5）——`@Transactional`，独立提交

单块失败只 warn 日志降级、不影响其余块与核心结果：派生状态属增强能力，缺失只降上下文质量，不破坏正确性（L1 缺失走滑动窗基线、L3 缺失少召回、task_board 缺失看板为空）。

### 4.3 L1 继承规则（`conversation_context_l1`，主键 conv_id）

新 convId 建新行，字段规则：

| 字段 | 规则 |
|------|------|
| `mid_answers` | JSON map 按 oldId→newId 重映射 key；**仅保留 key ∈ 前缀消息集**的条目 |
| `far_folded_msg_ids` / `far_summarized_msg_ids` | 逐 id 重映射；映射不到（不在前缀）则丢弃 |
| `far_summary` | 当且仅当 `far_summarized_msg_ids`（存量行回退 `far_folded_msg_ids`）**全部 ⊆ 前缀**时继承原文；否则置空（far 摘要描述了不在分支内的内容） |
| `near_n` / `mid_n` | 原样继承 |

正确性说明：压缩点 P 语义 =「P 之前已折叠」。分叉点 seq ≥ P 时全部折叠消息在前缀内，far/mid/folded 完整继承、Near 起点语义不变；分叉点 < P 时按上表裁剪，分支 L1 退化为滑动窗/重新按需演进，等价于该分支从早期重新压缩。与 `L1Compressor.partitionByPoint`（`ContextAssembler` 调用）的 msgId 成员判断兼容（丢掉的 id 不参与分区）。

### 4.4 L3 body 重挂（`L3IngestService` 新增批量入口，**仅 task**）

L3 body 原文层 v28 起**仅 task 落库**（chat 只保留 semantic 摘要层），且 chat 自动召回 `L3RecallService.recall` 走 `scene=chat + layer=semantic`、**不带 convId**（user 维度跨会话），按 msgId 排除 Near/Mid 命中。故：
- **chat**：无需处理——body 层不存在；semantic 段 id 为 `sem:{convId}:{ts}`，与分支 Near/Mid 的真实 msgId 不交集（排除集天然不命中），源会话 semantic 仍按 user 维度正常召回。
- **task**：body 层按 `(userId, tenantId, convId, msgId)` 落库，`session_search` scope=session 按 convId 过滤，分支不重挂则查不到继承历史。故对前缀内非空正文消息**批量重挂 body**（新增 `ingestForkBatch(...)`：复用 `upsertBody`，**用新 msgId + 新 convId**，跳过噪声门禁与 `sem:` 语义段——语义段由分支后续轮末写路径自然再生）。

### 4.5 task_board 快照拷贝

`task_board` 按 `message_id` 唯一、挂 `conversation_id`。前缀内快照行重映射 `message_id`（newId）+ `conversation_id`（新会话）后拷贝。作用：分支内历史消息 TaskBoard 展示 + fast 跨轮看板恢复（M0）在分支内可用。chat 会话无快照行，天然空转。

### 4.6 task 会话文件态隔离（worktree 分支）

- 分叉即建分支：`WorkspaceCheckoutService.createWorktree(workspaceId, userId, tenantId, branch, fromRef)`。
  - `branch = fork-{新convId 前 8 位}`
  - `fromRef` = 源会话 checkoutPath 对应 checkout 的分支名（`listCheckouts` 按 checkoutId 匹配 `CheckoutInfo.branch()`）；源无 checkout / 分支名为空时传 `null`（`createWorktree` 回退 `HEAD`，即裸库默认分支）。
  - 只继承**已提交**状态：`worktree add -b <fork> <源分支>` 从源分支 tip 起，未提交改动不随之。
- 新会话 `checkoutPath` **立即绑定**新 worktree 路径（不沿用 chat 的懒绑定，避免分支首调沙箱工具时懒绑定回源 checkout 失去隔离）。
- 后续沙箱 `cwd`、`PromptComposer` workspace.checkout-hint 均读会话 checkoutPath，零改动生效。

---

## 5. 各状态继承矩阵（总览）

| 状态 | 载体 | 继承方式 |
|------|------|----------|
| 会话正文/reasoning/steps/contentBlocks/usage | `chat_message` | 行拷贝（新 id + origin_msg_id） |
| 时间线重放（前端 hydrate） | 同上 | 零改动——前端读拷贝行即完整回放 |
| L1 压缩点 / mid / far | `conversation_context_l1` | §4.3 重映射 + 前缀过滤 |
| L2 KV Memory | `user_context_state`（user/workspace 维度） | **共享，不处理**（跨会话全局态） |
| L3 向量材料 | L3 body/语义段 | §4.4 body 重挂 |
| 路由 sticky（skill/agent seed） | `chat_message.routing_*` | 随行拷贝，`loadRoutingSeed` 零改动 |
| ReAct checkpoint | Redis AgentState | **不继承**——分支首轮全新 ReAct；拷贝的 assistant 消息可走既有「无 checkpoint + injectedBlocks」重放续跑路径 |
| task_board 审计 | `task_board` | §4.5 重映射拷贝 |
| 沙箱文件态 | git worktree | §4.6 新分支（仅已提交状态） |
| 审计日志 | `chat_audit_log` | 不拷贝（历史审计留源会话；分支新审计从零开始） |
| 用量日聚合 | `llm_usage_daily` | 不动（fork 非 LLM 调用，不产生重复计量；`usage_json` 快照随行拷贝仅作展示） |

---

## 6. 配置与 API

### 6.1 Nacos（`docs/nacos/sunshine-orchestrator.yaml`）

```yaml
agent:
  fork:
    enabled: true   # 纯新增显式入口、不改既有链路，默认开；改后跑 python scripts/sync_nacos.py 并重启 orchestrator
```

### 6.2 BFF

复用既有 `/conversations/**` 透传；若 BFF 为白名单式子路径路由，登记 `/conversations/{id}/fork` POST。

---

## 7. 前端（sunshine-ui）

1. **分叉入口**：`ChatView.vue` 消息 hover 操作区（复制按钮旁）对 assistant 且正文非空的 `completed` 消息展示「分叉」按钮（按钮位于 `canCopyAssistant(msg, idx)` 判定区内）→ 确认 → `chatSessions.ts` 新增 `forkConversation(convId, messageId)` → 成功后切入新会话（侧栏刷新天然出现新会话）。
2. **分支标识**：会话头部对 `forkedFromConvId` 非空会话展示「分叉」标签（`ConversationSummaryDto` 已透出）；侧栏不加视觉区分（保持简洁）。
3. 禁止冗余解释性文案；不新增本地步骤话术。

---

## 8. 验收（`scripts/verify_conversation_fork_live.py`）

| # | 场景 | 断言 |
|---|------|------|
| V1 | chat fork 基础 | 2 轮快聊 → fork 第 1 轮 assistant → 新会话消息数/seq/正文与源前缀一致，`origin_msg_id` 正确 |
| V2 | 分支上下文衔接 | 分支内发第 2 轮提问（依赖第 1 轮内容）→ 回答命中继承上下文；源会话不受影响 |
| V3 | L1 继承 | 分叉点 ≥ 压缩点：子 L1 行 far_summary/mid_answers/folded 与源一致且 key 已重映射；分叉点 < 压缩点：far_summary 为空、无悬空 id |
| V4 | 校验拒绝 | messageId 缺失/空白/数字（BFF 协变为字符串→走消息不存在） / STREAMING 消息 / 跨会话 messageId / 消息不存在 / 开关关闭 → `FORK_NOT_ALLOWED` |
| V5 | task fork 文件隔离 | task 会话内 exec 提交一个文件 → fork → 子 checkoutPath 指向新 worktree/新分支，文件可见；子内改动不回写源 checkout，源内新改动不进子 |
| V6 | task_board 继承 | fast 轮产生 todo → fork → 分支内 TaskBoard 恢复可见；源继续演进互不干扰 |
| V7 | 续跑兼容 | 分支内对拷贝的 interrupted assistant 消息触发续跑 → 走 injectedBlocks 重放路径正常完成 |

单测：`ConversationForkDtoTest`（DTO 字段透出）、`ConversationForkServiceTest`（拷贝/重映射/前缀过滤/压缩点前后两分支/worktree 分支/校验拒绝/降级不阻断）、`ConversationForkControllerTest`（messageId 类型与空白校验）、`ForkMaterializerTest`、`ForkStateInheritorTest`、`ForkBranchResolverTest`、`L3IngestForkBatchTest`。

---

## 9. 里程碑

| 阶段 | 内容 | 预估 |
|------|------|------|
| M1 | DDL + 实体/DTO + `ConversationForkService`（chat 全链路，含 L1/L3/task_board）+ 单测 | 1.5d |
| M2 | task worktree 分支联动（§4.6）+ V5/V6 验收 | 0.5d |
| M3 | 前端入口/标识 + `verify_conversation_fork_live.py` 全量验收 + 文档归档（CLAUDE.md 进度行 + implementation-plan） | 1d |
