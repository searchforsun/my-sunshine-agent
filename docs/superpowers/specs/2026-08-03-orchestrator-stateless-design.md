# orchestrator 完全无状态 + Activity 调度（三高）设计

> **日期**：2026-08-03 · **修订**：2026-09-12（v3：可行性代码复核落地 · 迁移波次步骤化）· 2026-08-12（v2：generation 粘连 → Activity 任意实例调度）  
> **状态**：📋 设计评审中 · **类型**：架构重构 · **编排层唯一 SSOT（无状态 / 扩缩）**  
> **现状**：物理仍为单实例 `sunshine-orchestrator`(:8200)；核心（Activity 调度、router/worker/context 三层拆分、执行态 Redis 化）**未落地**；已对齐：PlanNotebook 落 Redis、SSE 写/读 Redis Stream、`DistributedGenerationLock` Redis 分布式锁。  
> **对齐**（**均已归档**）：[planner-executor-rebuild](./archive/2026-08-05-planner-executor-rebuild-design.md) · [unified-routing v6](./archive/2026-07-29-unified-routing-design.md) · [request-decision D12](archive/2026-08-12-react-request-decision-planner-d12.md)

---

## 0. 目标与非目标

### 0.1 目标

1. **完全无状态**：执行态、句柄、锁、阻塞等待全部外置于 Redis/MySQL；进程内仅允许「当前 Activity 在飞的 LLM/工具连接」（可抛弃瞬态）。
2. **三高任意扩展**：同构 Worker 池水平扩缩；**每个可调度单元（Activity）可被任意实例领取执行**；失败/崩溃后 lease 过期回队，换机重跑，无需 sticky session。
3. **职责清晰的物理三层**：`orchestrator-router`（意图+路由+投递）· `orchestrator-worker`（Activity Runner 池）· `context-service`（异步上下文治理）。

### 0.2 成功判据（验收语言）

| # | 判据 |
|---|------|
| S1 | 任意 Worker 被 SIGKILL：进行中 Activity lease 过期后，**下一节点/下一任务在其他实例继续**（WF / Harness 默认自动续；策略可配） |
| S2 | 同一 Run 内相邻 `WF_NODE` / `AGENT_WORKER` 的 `workerId` 允许不同 |
| S3 | cancel / HITL confirm / Decision resolve / sandbox cancel 打到**非执行实例**均成功 |
| S4 | router / context-service 杀实例不影响进行中的 Activity |
| S5 | SSE 只读 Redis Stream；与执行实例无亲和 |

### 0.3 非目标

| 不做 | 原因 |
|------|------|
| 按角色拆「Planner 舰队 / Executor 舰队」两套部署 | 伪亲和，扩缩僵硬；应用同构池 + `activityType` |
| 把单次 LLM token 流拆到多机 | TCP 连接物理不可迁 |
| Activity 之间传未序列化 Java 对象 / 跨机 ThreadLocal bridge | 破坏无状态 |
| 将子 Agent 内部每个 think/tool 拆成 Activity | 过碎；整次 spawn = 一个 `AGENT_SUB` |
| 第一波就上 Temporal | 先 Redis 自研调度；`ActivityScheduler` 接口可替换 |
| 恢复 PlanApproval | 已由 [rebuild D5](./archive/2026-08-05-planner-executor-rebuild-design.md) 废弃 |

### 0.3.5 可行性评估（2026-09-12 代码复核）

**结论：方案可行，地基判断与代码现状一致；落地关键 = 把「内存 Future / 内存句柄」彻底改为「Redis 可跨实例唤醒」。推进策略：波次 A 立即实施（以小成本修复 S3 功能性缺陷，单实例下即产生控制面健壮性收益）；B 波以真实多实例需求为触发条件再启动。**

按成功判据 S1–S5 对照当前代码（`orchestrator` 仍为单实例 :8200）：

| 判据 | 现状（代码证据） | 结论 |
|------|-----------------|------|
| S1 SIGKILL 换机 | `RedisAgentStateStore`（TTL 7d）+ `GenerationJob` checkpoint + PlanNotebook(Redis) | 部分成立——仅「整段 ReAct」续跑；节点/任务级 checkpoint 未 Activity 化 |
| S2 相邻节点不同 workerId | `WorkflowExecutor` 单次 `Flux` 串行遍历节点（「串行 + 并行 fan-out/join」），节点间无调度边界 | ❌ 需重构为「节点入队 + 领取」（B1-2） |
| S3 非执行实例可取消 | `HitlTokenRegistry`/`DecisionRegistry` 内存 `CompletableFuture` waiter，跨实例 confirm 只删 Redis token（日志「无本地 waiter」）；`SpawnRunRegistry` 持有进程内 `agentRef` | ❌ 核心缺口（§6.2 → A1/A4） |
| S4 router 被杀不影响 | router 只读 `GenerationStreamService`（Redis Stream） | ✅ 基本具备 |
| S5 SSE 读 Stream 无亲和 | `subscribeToEnd` 已从 Redis Stream 读取 | ✅ 已具备 |

**正资产**：`DistributedGenerationLock`（Redis 锁 + ownerId + TTL 续期）可复用为 lease/锁实现模式；全套 `verify_*_live.py` 作各波次回归挂点（§10）。

**四个技术难点**：① 跨实例唤醒——`BRPOP` gate + Lettuce 连接预算（§6.2）；② 粒度收敛——`WorkflowExecutor`/`PlannerHarnessExecutor` 改「判依赖 + enqueue + 屏障聚合」；③ 幂等与双写——幂等键 + SSE 去重折叠，防 lease 过期双跑幽灵事件（§7）；④ 上下文自足装配——Worker/SUB 不再从父进程链路继承上下文（B2-1）。

### 0.4 与 v1（2026-08-03）的差异

| | v1 | v2（本文） |
|--|----|-----------|
| 调度粒度 | **整次 generation** 粘在一台；崩溃后用户续跑换机 | **Activity** 正常路径即可跨机 |
| Worker 职责 | 收整段 chat 请求并跑完 | 只 claim/跑 Activity |
| Router 职责 | HTTP 转发整段流到某 Worker | 意图路由 + **创建 Run + enqueue**；SSE 读 Stream |
| 逻辑 Planner/Worker | 仍同进程工具调用 | 逻辑角色不变；物理上各是（或挂在）Activity |

---

## 1. 硬约束与原则

### 1.1 物理不可迁（唯一硬约束）

活跃 LLM 流式 HTTP 连接绑定发起进程。策略：**不迁连接，缩短连接生命周期到单个 Activity**；Activity 结束释放连接；状态已落 Redis 后，后继 Activity 任意机领取。

`agent.streamEvents()` 冷流 + `doFinally` checkpoint（既有 AgentScope StateStore，TTL 7d）仍然有效——粒度从「整段 ReAct」收束为「本 Activity 内最后一次 think」。

### 1.2 设计原则

1. **状态外置**：Run / Activity / Notebook / WF checkpoint / 取消 / lease / SSE Stream 均在 Redis（冷审计 MySQL/ES 照旧）。
2. **同构可调度**：任意 Worker 可跑任意已声明的 `activityType`（可用标签做能力过滤，不是异构舰队）。
3. **至少一次 + 幂等**：lease 过期回队；同一 `activityId` 重跑必须安全。
4. **逻辑分层 ≠ 物理分层**：Planner / AgentRole.WORKER / SUB 是逻辑角色；物理只有 Router + Worker 池 + Context。
5. **先外置内存，再细粒度调度，再拆进程**：迁移波次见 §10。

---

## 2. 总体架构

```
 Client ──SSE──► Gateway ──► orchestrator-router (:8200)
                              │ 意图识别 / 统一路由 (fast|pro|workflow)
                              │ 创建 Run、写 meta、enqueue 首个 Activity
                              │ cancel/confirm 只写 Redis
                              │ SSE：订阅 Redis Stream（不绑执行机）
                              ▼
                           Redis
                           · run:{runId} meta / 取消 / 锁
                           · activity 队列 + lease + 结果
                           · PlanNotebook / WF checkpoint / AgentState
                           · gen:{runId}:stream（SSE）
                              ▲
                              │ claim / heartbeat / complete / fail
                 ┌────────────┴────────────┐
                 │ orchestrator-worker ×N  │  同构 Activity Runner 池 (:8201)
                 │ 仅持有当前 Activity 的  │
                 │ LLM/工具连接（瞬态）    │
                 └────────────┬────────────┘
                              │ Run 终态 → RocketMQ
                              ▼
                      context-service (:8202)
                      L1/L2/L3 异步治理
```

**关键变化**：

- 当前：「执行态在内存、缓冲在 Redis」+ generation 粘连。
- 目标：「**调度与状态全在 Redis**；Worker 只是可随时杀死的 Activity 执行器」。

---

## 3. 核心模型：Run + Activity

### 3.1 概念

| 概念 | 含义 |
|------|------|
| **Run** | 一次用户生成（对应现有 `generationId` / message 执行），含模式、scene、路由结果 |
| **Activity** | 可调度单元；**任意 Worker 可领取**；输入输出可序列化 |
| **Lease** | Worker 对 Activity 的租约；心跳续期；过期回队 |

### 3.2 Activity 类型

| type | 对应逻辑 | 输入（引用） | 输出 | 落地优先级 |
|------|----------|--------------|------|:----------:|
| `WF_NODE` | 静态 Workflow 单节点 | planId, nodeId, ctx 版本 | nodeResult；调度器 enqueue 后继 | **P0** |
| `AGENT_WORKER` | Harness `AgentRole.WORKER` 一任务 | taskId, H1 引用, toolWhitelist | handoff → H1 | **P1** |
| `AGENT_SUB` | `spawn_subagent` **整次** run | prompt, agentId?, parent refs | 子结果摘要 | **P1** |
| `PLAN_ROUND` | Harness 一轮规划/自判/综合 | H1 引用, trigger | 更新 taskQueue；enqueue Workers 或终答 | **P2** |
| `REACT_TURN` | 普通 ReAct 一轮（可选） | StateStore checkpoint | 更新 checkpoint / 终态 | **P3** |

> **粒度红线**：`AGENT_SUB` = 一次 spawn 全过程，**禁止**把子 Agent 内 think/tool 再拆 Activity。`REACT_TURN` 未就绪前，fast 模式可暂保留「单 Activity 包整段 ReAct」（仍外置状态，崩溃换机续跑），但不阻塞 P0–P2。
>
> **`WF_NODE` 粒度限定**：`WF_NODE` **只覆盖叶子执行节点**（`llm`/`agent`/`tool`/`answer`），把 `loop`（do-while）、`parallel`/`gateway`、`exclusive gateway`（互斥门）的**调度判断**继续留在 `WorkflowScheduler`——在 `complete` 时算后继、批量 `enqueue`，**不对 `FOR_ITERATION` 这类伪节点单独立 Activity**。否则每个 loop 迭代都被拆成独立 lease，调度开销与乱序风险不成比例（当前 `WorkflowExecutor` 为单次 `Flux` 内串行遍历节点，节点间本就无调度边界，须重构为「节点入队 + 领取」）。

### 3.3 调度接口（实现可 Redis，可日后 Temporal）

```java
public interface ActivityScheduler {
    String enqueue(ActivitySpec spec);
    /** 批量入队（一对多：WF 并行分支 / Harness 波次派发）。单条 enqueue 保留。 */
    List<String> enqueueBatch(List<ActivitySpec> specs);
    Optional<ActivityLease> claim(String workerId, Duration lease, Set<String> types);
    void heartbeat(String activityId, String workerId);
    void complete(String activityId, ActivityResult result);
    void fail(String activityId, ActivityError error);
    /** 依赖就绪判定 —— 由调度器算 ready 集，而非 Worker 硬编码等待。 */
    void onCompleted(String activityId, String dependsOn, Runnable ready);
}
```

**屏障语义**：「波次屏障」「父 Activity 等子结果」「dependsOn 波次」统一由 `enqueueBatch` + `onCompleted`（`dependsOn` 依赖键）表达；**ready 集就绪判定收敛到调度器**，禁止在 Worker 里硬编码等待（重回粘连）。

**后继怎么来**：

- `WF_NODE` complete → `WorkflowScheduler` 根据拓扑算 ready 节点，`enqueueBatch`（网关后可并行多 Activity）。
- `PLAN_ROUND` complete → 按 H1 taskQueue `enqueueBatch` 多个 `AGENT_WORKER`；全部完成后由屏障（Redis 计数 / `onCompleted` 聚合）触发下一 `PLAN_ROUND`。
- 父 Activity 需要子结果时：**enqueue 子 Activity + `onCompleted` 等待**，禁止本进程同步嵌套长跑导致粘连（HITL 等待除外，见 §6）。

### 3.4 Redis 键（最小集）

```
sunshine:run:{runId}                         Hash   meta/status/mode/scene
sunshine:run:{runId}:cancel                  String 取消标记
sunshine:run:{runId}:lock:msg                String 消息互斥
sunshine:run:{runId}:stream                  Stream SSE
sunshine:run:{runId}:heartbeat               String Run 级存活（可选，聚合展示）

sunshine:activity:queue                      List/ZSET  待领取
sunshine:activity:{activityId}               Hash   spec/status/type/runId
sunshine:activity:{activityId}:lease         String workerId + TTL
sunshine:activity:{activityId}:cancel        String 单 Activity 取消（含 SUB）
sunshine:activity:{activityId}:result        String/Hash 完成结果

sunshine:plan:notebook:{sessionId}           String PlanNotebook JSON（对齐 rebuild）
sunshine:workflow:ckpt:{planId}              Hash   节点进度 + ctx
sunshine:agent:state:{...}                   既有 StateStore
sunshine:hitl:... / sunshine:toolrun:...     见 §6
```

---

## 4. 执行流（按模式）

### 4.1 公共入口（router）

```
用户请求 → orchestrator-router
  → 鉴权透传 x-user-id（只读）
  → 统一资源路由（L0–L3）→ RoutingResult
  → 用户显式 executionMode：fast | pro | workflow（routing v6）
  → 创建 Run meta + 消息锁
  → enqueue 首个 Activity：
       workflow → 首个 ready WF_NODE（可多个）
       pro      → PLAN_ROUND
       fast     → REACT_TURN（或过渡期 SINGLE_REACT 包整段）
  → 返回 SSE：订阅 sunshine:run:{runId}:stream
```

Router **不**持有 LLM 连接，**不**转发「整段执行」到固定 Worker。

### 4.2 workflow：节点级跨实例（P0）

```
claim WF_NODE → 读 ckpt → 执行单节点 → 写结果/推进 schedule
  → enqueue 下一波 ready 节点 → complete
```

暂停 / 节点 Recovery / HITL：节点边界落 Redis；resume = 再 enqueue（现为内存 `WorkflowPauseService`，波次 A 迁到 run/plan 维度 Redis Hash）。

**验收**：node-1 在 Worker-A，node-2 在 Worker-B；杀 A 不影响已入队的 node-2，进行中 node 回队后换机。

### 4.3 pro（Planner-Executor）：跨实例（P1+P2）

对齐 [rebuild](./archive/2026-08-05-planner-executor-rebuild-design.md) 单一循环，物理映射为：

```
PLAN_ROUND (任意机)
  → enqueue AGENT_WORKER×N（dependsOn 波次；任意机，可并行）
  → （Worker 内 spawn）enqueue AGENT_SUB（任意机）
  → 屏障：波次全部 complete
  → PLAN_ROUND 自判 / 重规划 / 综合回答
  → 写 Stream → Run 终态
```

H1 PlanNotebook **仅 Redis**（rebuild S2）；handoff 双写规则不变，但写入方是完成 `AGENT_WORKER` 的任意实例。

### 4.4 fast（ReAct）

- **目标态**：可选 `REACT_TURN` 细切。
- **过渡态**：一个 Activity 跑完整段 ReAct + 既有 StateStore checkpoint；崩溃 = lease 过期换机续跑（等同 v1 generation 续跑，但已纳入调度器）。

> **`fast` 粒度决策**：切 `REACT_TURN` 需把 StateStore checkpoint 精确到 turn，而 `fast` 为单任务短耗时场景，成本高、收益仅「fast 跨机」。`fast` 保持「单 Activity 包整段 ReAct」：只外置状态、不细切，精力留给 P0–P2；`REACT_TURN` 仅作波次 D 可选灰度。

### 4.5 子 Agent（`AGENT_SUB`）

- **是**：整次 spawn = 一个 Activity。
- **否**：不拆内部 think/tool。
- 父（`AGENT_WORKER` 或过渡期 ReAct）`enqueue` + await；取消写 `activity:{id}:cancel`（吸收现 `SpawnRunRegistry` 语义）。
- **取消语义重构**：现 `SpawnRunRegistry` 靠 `bindAgent`→`agent.interrupt()` **持有进程内 Agent 对象**跨机（`SpawnRunRegistry`/`HitlTokenRegistry`/`AsyncToolRunRegistry` 均为「内存对象 + Redis 状态」骈合体，confirm/resolve 打在非执行实例上是哑的）。跨实例后新 Worker **未必持有该 Agent 引用**。改为：**丢弃 `agentRef`**，取消 = 该 `AGENT_SUB` Activity 哨兵检测 `activity:{id}:cancel` 标记 → 结束本 Activity 并 `fail(cancelled)`；终态 SSE 由「`SpawnRunRegistry.cancel` 直写 GenerationJob」改为「经 Activity 结果回写 Stream」。
- 深度与预算：沿用 `max-sub-agents` / 沙箱同族预算。

---

## 5. 物理三层

### 5.1 orchestrator-router（:8200）

| 职责 | 模块 |
|------|------|
| HTTP：会话 CRUD、`/chat/stream`（建 Run+SSE）、`/generations/*` 查询 | `controller/` `conversation/` |
| **意图识别与统一路由**（L0–L3） | `routing/` |
| 查询改写、审计投递、只读 Catalog 缓存 | `rewrite/` `audit/` `catalog/` |
| **Activity 投递**（enqueue）、cancel/confirm 写 Redis | 调度客户端 |

**不包含**：LLM 长连接、Activity 执行循环、PlanNotebook 业务写入（只读查询可）。

### 5.2 orchestrator-worker（:8201）

| 职责 | 模块 |
|------|------|
| Activity claim 循环 + lease 心跳 | 新增 `activity/` |
| `WF_NODE` / `PLAN_ROUND` / `AGENT_WORKER` / `AGENT_SUB` /（后）`REACT_TURN` Runner | `execution/` `agent/` `plan/` |
| 事件写入 Run Stream、Timeline per-activity 上下文 | `generation/`（演化为 Stream 聚合）`processing/` |
| HITL / Decision 阻塞（等 pub/sub） | `hitl/` `decision/` |
| 沙箱工具句柄（Redis） | `sandbox/` |
| TaskBoard 投影写 Redis | `taskboard/` |

**扩缩容指标**：进行中 Activity 数 / lease 数 / 队列积压。缩容：停 claim → 等本机 Activity 结束或取消。

### 5.3 context-service（:8202）

L1 压缩 / L2 提取 / L3 摄入 / Catalog·Prompt 刷新；消费 `sunshine-context-turn-completed`（Run 终态后）。与流式路径解耦。

### 5.4 层间契约

| 调用方 | 被调方 | 方式 |
|--------|--------|------|
| router | Redis | 建 Run、enqueue、cancel、SSE 读 Stream |
| worker | Redis | claim、lease、结果、checkpoint、Stream 写 |
| worker | llm-gateway / rag / sandbox / resource-manager | HTTP |
| worker | context-service | RocketMQ 异步（Run 完成） |
| BFF | router | `lb://sunshine-orchestrator-router` |

**删除 v1 的「router HTTP 透传整段 SSE 到固定 worker」**——改为「router 只读 Stream」。

---

## 6. 跨实例控制面（由 v1 保留并升到 Activity）

### 6.1 Run / Activity 取消

```
sunshine:run:{runId}:cancel
sunshine:activity:{activityId}:cancel
```

- 任意实例写标记；执行机哨兵（每 N chunk / 200ms）检测后 dispose 本机连接并 `fail`/`complete(cancelled)`。
- Run 取消：级联标记所有未完成子 Activity。
- 沙箱取消：句柄在 Redis，任意机直接调 sandbox-service（无需哨兵）。

> **AGENT_SUB 取消路径（接 §4.5）**：run 级联标记所有子 Activity 时，`AGENT_SUB` 走**哨兵检测取消标记 → 结束本 Activity 并 `fail(cancelled)`**，不再 `agent.interrupt()`（跨实例后无进程内 Agent 引用）。

### 6.2 HITL / Decision / Recovery（跨实例唤醒：BRPOP gate）

**唤醒模型**：HITL / Decision / 子 Agent 等待的本质是 **1:1 定向阻塞**（一个执行机在等，某个特定 resolve 唤醒它），**不是广播**。故**不用 pub/sub**（多实例会同时唤醒全部等待 Worker → 惊群），采用 Redis **`BRPOP`/`BLPOP` 到 `activity:{activityId}:gate` 队列**：执行机 `BRPOP` 阻塞，confirm/resolve 方 `LPUSH` 唤醒 + 结果 key 双写防丢。天然 1:1、可跨实例、无惊群。`request_decision`（含 Planner D12）复用同一模式。~~PlanApproval~~ 不恢复。

**实现步骤**：

| # | 步骤 | 要点 |
|---|------|------|
| 1 | 落地 `RedisBlockingNotifier` | 暴露 `await(gateKey, timeout)` / `resolve(gateKey, payload)`；payload JSON 与结果 key 双写，`BRPOP` 超时后兜底读结果 key |
| 2 | 执行机 await 渠道切换 | `HitlTokenRegistry` / `DecisionRegistry` 的 `waiters`（内存 `CompletableFuture`）改为经 `RedisBlockingNotifier` 阻塞读；确认/取消后仍显式删 Redis token |
| 3 | **Lettuce 连接预算**（实施硬约束） | Lettuce 共享连接上发阻塞命令会卡死全部其他命令，**每条并发阻塞等待占用一条专属连接**（`BRPOP` 须 dedicated connection）。Worker 并发等待数 = 连接数：调大连接池并设 `maxWait`，或改「短超时轮询 gate key（如 500ms）」折中实现 |
| 4 | Recovery 复用 | Workflow 节点 Recovery / sandbox cancel resolve 走同一 `await/resolve` 契约 |

> **现状缺口（代码证据）**：`HitlTokenRegistry.confirm` 命中本地 waiter 才 `complete`，跨实例只删 Redis token、**唤醒不了执行机**（日志 `无本地 waiter（可能已超时或其它实例）`）。这是 S3 的核心缺口，`RedisBlockingNotifier` 正是为此设计——须把执行机 await 渠道从内存 Future 换成 Redis 阻塞读。

### 6.3 锁与暂停

- 消息锁：`run:{runId}:lock:msg` Redis SETNX。
- Workflow 暂停：Redis Hash（plan/run 维度）；resume enqueue。

### 6.4 StepEventBridge

**改造目标**：消除跨请求单例驻留——上下文 **per-Activity**（或 per-Run 但存 Redis）；跨 Activity 只共享 Redis 中的 timeline/seq 约定，不共享堆内 Map。

**实施步骤**：

| # | 步骤 | 要点 |
|---|------|------|
| 1 | 去 static 化 | `StepEventBridge` 的 static registry 改 Spring Bean 注入，调用方（`WorkflowExecutor` / `SpawnRunRegistry` / `PlannerHarnessLoop` 等）改构造注入 |
| 2 | 生命周期绑定 | bridge 会话创建/销毁绑定 Activity claim→complete/fail 全周期，禁止跨请求残留（含 HITL 预批 `grant/consumeHitlPreApproval`） |
| 3 | 跨机聚合约定 | timeline/seq 约定落 Redis；跨 Activity 事件经 §6.4-seq 统一 INCR 分配 |

> **seq 跨机乱序**：现 `GenerationJob` 的 SSE seq 为进程内 `AtomicLong`（本机单调递增假设，注释明言「要求写入单调递增」）。跨实例后多 Worker 并发写同一 run Stream，**seq 分配改为 Redis `INCR`（`sunshine:run:{runId}:seq`）**，禁止本机单调假设（呼应 §12「seq 分配改 Redis INCR」）。

### 6.5 心跳

| 级别 | 用途 |
|------|------|
| Activity lease TTL | **调度正确性**（过期回队） |
| Run heartbeat（可选） | 前端「仍在跑」与孤儿检测 |
| SSE orphan | Stream 侧超时 → 可标 INTERRUPTED；自动续跑由调度器回队完成时可不依赖用户点击（WF/Harness 默认） |

> **回队提示**：lease 过期回队 ≠ 换机重跑。**回队时应在 `run:{runId}:stream` 写 `step_delta(activity-requeued)` 或复用 running 状态心跳**，否则前端已在 SSE `completed` 后又见 `activity pending`，出现「已结束又活过来」二义。与 §12「lease 回队要写 Stream 提示」呼应。

---

## 7. 幂等、失败与降级

| 场景 | 行为 |
|------|------|
| Worker 崩溃 | lease 过期 → Activity 回队 → 他机重跑（at-least-once） |
| Activity 业务失败 | 按类型重试上限 → fail → 父级屏障感知 → WF 补偿 / Harness replan / Run `completed_with_errors` |
| Planner 全失败 | 对齐 rebuild：`degraded_react`（enqueue fast 路径或标记降级） |
| Redis 队列不可用 | 拒绝新 Run；进行中尽量落盘审计；不静默改模式 |
| 重复 complete | 幂等：已终态忽略 |

**幂等要点**：`activityId` 稳定；WF 节点写结果用节点版本号；Worker handoff 写 H1 用 taskId 占位，重复执行覆盖或跳过 `done`。

**双写冲突防范（at-least-once 的 SSE 与副作用去重）**：lease 过期 ≠ Worker 死亡（GC 停顿 / 网络分区下旧实例可能仍在消费 LLM 流），新实例重跑同节点会产生**同一节点两份 SSE 事件 + 工具双副作用**。约束：

1. complete/fail 前须 re-validate lease（Lua：lease 未过期才允许终态写入）；lease 已易主则丢弃本机结果。
2. SSE 读侧按 `activityId` + 幂等键**去重折叠**——同一节点第二份事件流覆盖或丢弃，`PlanNodeDrawer` attempts 不出现幽灵记录。
3. 工具侧幂等：业务工具尽量自然幂等或带幂等键（工具执行登记以 `activityId` 去重）。

---

## 8. 逻辑角色 ↔ Activity（防混淆）

| 逻辑（4.14 / ReAct） | 物理 |
|---------------------|------|
| Planner | 通常跑在 `PLAN_ROUND` Activity 内 |
| AgentRole.WORKER | `AGENT_WORKER` Activity |
| AgentRole.SUB | `AGENT_SUB` Activity |
| 静态 WF 节点 | `WF_NODE` Activity |
| orchestrator-worker **服务** | 同构进程池，可跑上述任意类型 |

跨任务共享记忆仍是 **H1 PlanNotebook**（rebuild S4：无第三份 KV）；与「Activity 跨机」正交。

---

## 9. 周边服务

| 服务 | 要求 |
|------|------|
| **sandbox-service** | Session/Invocation 句柄 → Redis；推荐 Docker remote + `sessionId→host`（多实例） |
| **llm-gateway / rag / workflow-manager / biz-simulator** | 已基本无状态，多实例即可 |
| **gateway / bff / auth-center** | BFF 下游改 `lb://sunshine-orchestrator-router`；无需 sticky |
| **start.py** | 多实例端口偏移 + 按 `nacos_name+port` 精确 stop |

---

## 10. 迁移波次（步骤化）

> 每个波次 = 目标 → 步骤表（编号与 Live 挂钩对应）→ Live 验证 → 出口判据。**顺序硬约束：A → B1 → B2/B3 → C；禁止未外置内存就拆进程；禁止未 Activity 化就按角色拆舰队。** 波次 A 价值独立（单实例下即修复 S3 控制面缺陷），立即实施；B 波以真实多实例扩缩需求为启动触发条件。

### 波次 A — 内存外置（S3 公共前置，价值独立）

**目标**：控制面（取消 / 确认 / 暂停 / 句柄 / Bridge / seq 约定）全部可跨实例；崩溃可续跑（仍可 generation 粘连）。产出接口（`RedisBlockingNotifier` 等）为 B 波直接复用。

| # | 步骤 | 涉及现状 | 产出 |
|---|------|----------|------|
| A0 | Redis 高可用前置（哨兵/集群 + AOF） | 单点 Redis | 调度 SSOT 可用性基线 |
| A1 | `RedisBlockingNotifier`（§6.2 步骤表：await/resolve + Lettuce 连接预算） | 新增 | 跨实例定向唤醒原语 |
| A2 | HITL / Decision / Recovery await 渠道切换到 A1 | `HitlTokenRegistry` / `DecisionRegistry` 内存 `waiters` | S3 的 confirm/resolve 跨实例成立 |
| A3 | Workflow 暂停 / 消息锁 → Redis | `WorkflowPauseService.byMessage`、`GenerationRegistry.messageLocks`（内存 Map） | 暂停/锁跨实例 |
| A4 | 工具取消 / Spawn 取消句柄 → Redis + 哨兵（对齐 §4.5 取消语义：弃 `agentRef`） | `CancellableToolRunRegistry` / `SpawnRunRegistry` / `AsyncToolRunRegistry` | S3 的 cancel 跨实例成立 |
| A5 | `StepEventBridge` 去 static 化 + per-Activity 生命周期（§6.4 步骤表 1–2）；seq 约定定稿（Redis INCR，`sunshine:run:{runId}:seq`） | `StepEventBridge` static registry、`GenerationJob.seq` | 时间线跨机不乱序 |
| A6 | Run 级 heartbeat / 孤儿检测 | 新增 | 前端「仍在跑」可信 |

**Live 验证**：`verify_hitl_live.py`（confirm 打到非执行实例专项）· `verify_decision_live.py` · `verify_pause_resume_consistency.py` · `verify_sandbox_tool_cancel_live.py` · `verify_spawn_subagent_live.py`

**出口判据**：S3 成立（cancel/confirm/resolve/Recovery 任意实例成功）；杀实例后 HITL/Decision 可续。

### 波次 B1 — Activity 骨架 + `WF_NODE`

**目标**：S1/S2 对静态 Workflow 成立——节点级跨机调度 + 屏障聚合。

| # | 步骤 | 要点 |
|---|------|------|
| B1-1 | `ActivityScheduler` Redis 实现（§3.3 接口全集：enqueue / enqueueBatch / claim / heartbeat / complete / fail / onCompleted）+ Worker claim 循环 + lease 心跳 | 复用 `DistributedGenerationLock` 的锁/续期模式；lease Lua 终态 re-validate（§7） |
| B1-2 | `WorkflowExecutor` 重构为「节点入队 + 领取」；`WF_NODE` 仅叶节点（§3.2 粒度红线）；loop/parallel/gateway 调度留 `WorkflowScheduler` | complete 时算后继、`enqueueBatch` |
| B1-3 | router 改「建 Run + enqueue 首节点 + SSE 读 Stream」（§4.1） | 删「HTTP 透传整段执行」 |
| B1-4 | 幂等与 SSE 去重折叠落地（§7 双写防范 1–3） | 节点版本号 + `activityId` 去重 |
| B1-5 | `agent.activity.enabled` 灰度开关（§11）+ 回队 Stream 提示（§6.5） | WF 先开，其余模式不动 |

**Live 验证**：`verify_workflow_studio_live.py` · `verify_exclusive_gateway_live.py` · `verify_loop_live.py` · 节点跨机专项（node-1 在 Worker-A，node-2 在 Worker-B；杀 A 不影响已入队 node-2）

**出口判据**：S1/S2 对静态 WF 成立；同一 Run 相邻节点 `workerId` 不同且无 SSE 重复/乱序。

### 波次 B2 — `AGENT_WORKER` + `AGENT_SUB`

**目标**：Harness Worker 与子 Agent 跨机；取消对齐 activity cancel。

| # | 步骤 | 要点 |
|---|------|------|
| B2-1 | **上下文自足装配**：Activity 输入引用 = Redis 序列化引用（而非父进程对象）；Worker/SUB 独立走 `AssembledContext.forSubAgent()` + `skillId` → `PromptComposer`、工具白名单、L0–L3 装载 | 本波主要工作量；`AssembledContext.forSubAgent()` 语义不变 |
| B2-2 | Harness 执行路径改 enqueue：Worker 任务 → `AGENT_WORKER`；spawn → `AGENT_SUB`（整次 spawn = 一个 Activity，粒度红线 §3.2） | handoff 双写规则不变，写入方为完成 Worker 的任意实例 |
| B2-3 | 取消对齐 §4.5/§6.1：`activity:{id}:cancel` 哨兵检测 → `fail(cancelled)` → 终态经 Stream 回写 | 弃 `SpawnRunRegistry.agentRef` / 直写 GenerationJob 路径 |
| B2-4 | 上下文压缩触发点迁移：Run 终态事件（原进程内收尾钩子）→ 跨机可达 | 保证 L1/L2/L3 在任意完成实例上触发一次 |

**Live 验证**：`verify_spawn_subagent_live.py`（跨机取消专项）· `verify_planner_executor_live.py`（Worker 跨机）· `verify_taskboard_interrupt_live.py`

**出口判据**：Worker/SUB 在非 router 实例执行；取消打到任意实例均生效且 SSE 终态正确。

### 波次 B3 — `PLAN_ROUND`

**目标**：Planner 循环 Activity 化，跨机屏障聚合。

| # | 步骤 | 要点 |
|---|------|------|
| B3-1 | Planner 一次 ReAct run → `PLAN_ROUND` Activity；dispatch 波次 → `enqueueBatch(AGENT_WORKER)` + `onCompleted` 屏障 | 对齐 rebuild 单一循环；预算/重规划语义不变（§8.1 长负载档沿用） |
| B3-2 | Planner 自判/重规划/综合回答在 `PLAN_ROUND` complete 前收束；`degraded_react` 降级路径（§7）接通 | 屏障失败 → 父级感知 → replan |

**Live 验证**：`verify_planner_executor_live.py`（Planner 与 Worker 不同实例）· `verify_decision_live.py`（Planner D12 跨实例 re-await）

**出口判据**：S1/S2 对 pro 模式成立；波次屏障不依赖任何固定实例。

### 波次 C — 物理拆分与周边（须在 B1 验收后）

| # | 步骤 | 要点 |
|---|------|------|
| C1 | 拆 `orchestrator-router`(:8200) / `orchestrator-worker`(:8201) / `context-service`(:8202) | 职责边界按 §5；同一代码库按 profile 装配复用 |
| C2 | BFF 下游改 `lb://sunshine-orchestrator-router`；gateway 路由同步 | 无需 sticky |
| C3 | sandbox-service 句柄 Redis 化 + `sessionId→host`（多实例） | §9 |
| C4 | `start.py` 多实例端口偏移 + `nacos_name+port` 精确 stop；`JVM_HEAP_BY_SERVICE` 登记新服务 | §9 |
| C5 | CLAUDE.md 端口表 / 服务全景（§13）更新；文档归档 | — |

**Live 验证**：全量 `verify_*_live.py` 回归 + S1–S5 全判据复测。

### 波次 D（可选，不承诺排期）

| # | 步骤 | 要点 |
|---|------|------|
| D1 | `REACT_TURN` 细切灰度（`fast` 默认仍单 Activity 包整段，§4.4） | 仅当 fast 跨机有真实需求 |
| D2 | `ActivityScheduler` 换 Temporal，业务 Runner 不动 | 接口窄（§3.3）已预留 |

---

## 11. 配置（Nacos 草案）

```yaml
agent:
  activity:
    enabled: false
    claim-batch-size: 1
    lease-ttl-ms: 30000
    heartbeat-interval-ms: 5000
    max-retries-per-activity: 2
    queue-key: sunshine:activity:queue
    auto-requeue-on-worker-death: true   # WF/Harness 默认 true
  execution:
    harness:
      # 沿用 rebuild §8.1（v7 长负载档：4h 墙钟 / Worker 1h 等）；物理执行改为 Activity 后语义不变
      enabled: false
```

灰度：`agent.activity.enabled`；WF 可先开，Harness/ReAct 后开。  
Notebook 键：`sunshine:plan:notebook:{sessionId}`（与 rebuild §5.1 v7 一致）。

---

## 12. 风险与对策

| 风险 | 对策 |
|------|------|
| 调度实现变成二次 Temporal | 接口窄；B 波只做清单语义；复杂度爆则波次 D 换引擎 |
| at-least-once 双写业务副作用 | 节点/task 级幂等；工具侧尽量自然幂等或幂等键 |
| SSE 与执行脱节导致「假死」 | Run 级聚合状态 + 队列积压指标；lease 回队要写 Stream 提示 |
| Bridge/Timeline seq 跨机乱序 | seq 分配改 Redis INCR；禁止本机单调假设 |
| **跨实例唤醒失效（S3）** | 弃内存 `CompletableFuture`；执行机 `BRPOP activity:{id}:gate` 定向阻塞，resolve 方 `LPUSH`（见 §6.2，勿用 pub/sub） |
| **Lettuce 阻塞命令卡死共享连接** | 每条并发 `BRPOP` 等待占用一条专属连接；调大连接池 + `maxWait`，或改短超时轮询 gate key（见 §6.2 步骤 3） |
| **lease 过期双跑 → SSE 幽灵事件 / 工具双副作用** | 终态写入前 re-validate lease（Lua）；SSE 读侧按 `activityId` + 幂等键去重折叠；工具幂等键（见 §7） |
| **WF_NODE 节点过碎** | 仅叶节点切 Activity；loop/parallel/gateway 调度逻辑留 `WorkflowScheduler`（见 §3.2 粒度红线） |
| **Redis 成为调度 SSOT 单点** | 波次 A 即要求 Redis 高可用（哨兵/集群 + AOF）；队列不可用时拒绝新 Run（§7），不静默降级 |
| 过早物理拆分 | 波次 C 必须在 B1 验收后 |

---

## 13. 改造后服务全景

| 类别 | 服务 | 端口 | 实例 | 状态特征 |
|------|------|:----:|:----:|----------|
| 接入 | gateway / bff / auth-center | 8000/8001/8100 | 多 | 无状态 |
| 编排 | **orchestrator-router** | 8200 | 多 | 无状态（意图+路由+投递） |
| 编排 | **orchestrator-worker** | 8201 | 多 | 仅当前 Activity 连接 |
| 编排 | **context-service** | 8202 | 多 | 无状态异步 |
| 能力 | tool-service / resource-manager / sandbox / workflow-manager / llm-gateway / rag | 8210/8240/8226/8230/8300/8400 | 多 | 见 §9 |
| 模拟 | biz-simulator | 8700 | 多 | 无状态 |

---

## 14. 关联文档

| 文档 | 关系 |
|------|------|
| [planner-executor-rebuild](./archive/2026-08-05-planner-executor-rebuild-design.md) | 逻辑 Planner/Worker/H1；本文提供物理 Activity 映射 |
| [unified-routing v6](./archive/2026-07-29-unified-routing-design.md) | router 侧 fast/pro/workflow；本文负责投递哪种首 Activity |
| [request-decision D12](archive/2026-08-12-react-request-decision-planner-d12.md) | Planner HITL；阻塞走 §6.2 |

---

## 15. 一句话

**完全无状态 = 状态全在外部；三高 = 同构 Worker 对 Activity 任意领取。**  
Router 做意图与路由；Worker 只跑可调度单元；Workflow 节点、Harness Worker、子 Agent 均为 Activity——不是 Plan/Execute 两套服务。
