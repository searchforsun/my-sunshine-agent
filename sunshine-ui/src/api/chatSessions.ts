/**
 * 多会话聊天管理 —— 每对话独立 DOM 容器 + StreamMarkdownRenderer
 * 切换只是显示/隐藏容器，不销毁、不中断后台渲染
 */
import { ref, computed } from 'vue'
import type { ChatMessage } from './chat'
import {
  applyStreamError,
  hydrateStreamError,
  isAbortError,
  isPageUnloading,
} from './streamError'
import { stampTimelineEnded, stampTimelineStarted } from './timelineMessageClock'
import { apiHeaders, useAuthStore } from '../stores/authStore'
import {
  loadActiveGeneration,
  clearActiveGenerationIfMatch,
} from '../composables/useActiveGeneration'
import { resolveBffStreamBase } from './config'
import { useChatStore } from '../stores/chatStore'
import { isConversationNotFoundError, throwIfHttpError, throwIfNotEventStream } from './apiError'
import {
  applyHitlDecision as applyHitlDecisionToSteps,
  reapplyPendingHitl,
  getPendingHitlConfirmations,
  setPendingHitlConfirmations,
  removePendingHitlConfirmationList,
} from './hitlSteps'
import { applyRecoveryDecision as applyRecoveryDecisionToSteps } from './recoverySteps'
import {
  pauseRunningWorkflowNodes,
  reactivatePausedStepsForResume,
  reactivatePausedPlanHitlNodes,
  resetStepsForReactResume,
} from './processingStepsPause'
import { isExecutionRestartMessage, isReactAssistantMessage, resolveResumeMode } from './resumeMode'
import {
  clearSegmentIdRemap,
  joinedContentBlocks,
  normalizeRestoredInterleavedContent,
  pruneContentBlocksForReactResume,
  stripPlanDrawerLeakFromMessage,
} from './contentInterleave'
import { notifyCompletedIfNeeded } from './conversationAttentionNotify'
import {
  getOrCreateSession,
  getSessionRegistry,
  type SendOptions,
  type SessionState,
} from './chatSessionRegistry'
import { bumpAssistantMessage, flushAssistantMessageBump } from './chatSessionMutations'
import { hasActiveStep, settleRunningSteps } from './processingSteps'
import { consumeChatSseStream } from './chatSessionSseConsumer'
import { requestSandboxWorkspaceRefresh } from '../composables/sandboxWorkspaceRefresh'
import { getWriteHitlMode } from '../composables/useWriteHitlMode'

const API_BASE = () => resolveBffStreamBase()
const sessions = getSessionRegistry()

/**
 * 流式请求头：Gateway 按 X-Conversation-Kind 分档读空闲超时（task=720s，其余全局 360s），
 * 覆盖 task 会话长思考期（docs/nacos/sunshine-gateway.yaml sunshine-bff-api-task 路由）
 */
function streamHeaders(conversationId: string): Record<string, string> {
  const headers = apiHeaders()
  const kind = useChatStore().conversations.find(c => c.id === conversationId)?.kind
  if (kind === 'task') {
    headers['X-Conversation-Kind'] = 'task'
  }
  return headers
}

/** 图片-only 消息的占位正文：后端 ChatController.validateRequest 要求 content 与 resumeMessageId 二者必有其一 */
const IMAGE_ONLY_PLACEHOLDER = '请查看图片'

export function useChatSessions(
  onChunk?: (sessionId: string, data: string) => void,
  onSessionEnd?: (id: string) => void,
  onProgress?: (sessionId: string) => void,
  onConversationMeta?: (sessionId: string, convId: string) => void,
  onStaleConversation?: () => Promise<string | null>,
  onSandboxSession?: (sessionId: string, conversationId: string) => void,
  onConversationTitle?: (conversationId: string, title: string) => void,
) {
  const activeId = ref<string | null>(null)
  const sseHooks = { onChunk, onProgress }

  const activeSession = computed(() => {
    const id = activeId.value
    return id ? getOrCreateSession(id) : null
  })

  const messages = computed(() => {
    const session = activeSession.value
    if (!session) return [] as ChatMessage[]
    void session.streamRevision
    return session.messages as ChatMessage[]
  })
  const streamRevision = computed(() => activeSession.value?.streamRevision ?? 0)
  const loading = computed(() => activeSession.value?.loading ?? false)
  const activeContainer = computed(() => activeSession.value?.containerEl ?? null)
  /** 与 cancelSpawnSubagent / cancel 同源：session.generationId → active-generation 回退 */
  const generationId = computed(() => {
    const s = activeSession.value
    if (!s) return ''
    if (s.generationId) return s.generationId
    const stored = loadActiveGeneration()
    return stored?.conversationId === s.id ? stored.generationId : ''
  })

  function mountContainer(session: SessionState, parent: HTMLElement): void {
    if (session.mounted) return
    if (!session.containerEl.parentElement) {
      parent.appendChild(session.containerEl)
    }
    session.containerEl.style.display = ''
    session.mounted = true
  }

  function unmountContainer(session: SessionState): void {
    session.containerEl.style.display = 'none'
    session.mounted = false
  }

  function switchTo(id: string): void {
    if (activeId.value) {
      const old = sessions.get(activeId.value)
      if (old) unmountContainer(old)
    }
    activeId.value = id
  }

  function clearActive(): void {
    if (activeId.value) {
      const s = sessions.get(activeId.value)
      if (s) {
        s.abort?.abort()
        s.containerEl.remove()
        sessions.delete(activeId.value)
      }
      activeId.value = null
    }
  }

  /** 摘除活跃会话视图但不中断流：切新任务模式等场景，后台生成继续（与普通会话间切换同语义） */
  function detachActive(): void {
    if (activeId.value) {
      const old = sessions.get(activeId.value)
      if (old) unmountContainer(old)
    }
    activeId.value = null
  }

  function ensureActive(id: string): void {
    if (activeId.value !== id) switchTo(id)
  }

  async function send(rawContent: string, conversationId?: string | null, options?: SendOptions): Promise<void> {
    ensureActive(conversationId ?? '')
    await runSend(rawContent, conversationId, options)
  }

  /**
   * 后台发送：不切换当前激活会话（用户视图不被抢占），SSE 在会话自身状态下后台运行。
   * 流式增量写入会话消息数组（切回时 hydrate 对齐），结束后经 onSessionEnd 驱动该会话队列继续出队。
   */
  async function sendInBackground(rawContent: string, conversationId?: string | null, options?: SendOptions): Promise<void> {
    await runSend(rawContent, conversationId, options)
  }

  async function runSend(rawContent: string, conversationId?: string | null, options?: SendOptions): Promise<void> {
    const convId = conversationId ?? activeId.value
    // 空文本 + 有图 = 图片-only 消息，放行；无图空文本仍拦截
    if (!convId || (!rawContent.trim() && !options?.imageUrls?.length)) return
    const content = rawContent.trim() ? rawContent : IMAGE_ONLY_PLACEHOLDER

    const s = getOrCreateSession(convId)
    if (s.loading) return

    const pref = options?.executionPreference ?? 'fast'
    // 乐观气泡显示原文（图片-only 为空，缩略图即内容）；占位正文仅用于过网关校验
    const userMsg: ChatMessage = { role: 'user', content: rawContent, executionPreference: pref }
    if (options?.imageUrls?.length) userMsg.imageUrls = [...options.imageUrls]
    stampTimelineStarted(userMsg)
    s.messages.push(userMsg)
    s.loading = true
    s.generationId = undefined
    const assistantMsg: ChatMessage = { role: 'assistant', content: '', reasoning: '', steps: [], status: 'streaming' }
    stampTimelineStarted(assistantMsg)
    s.messages.push(assistantMsg)

    s.abort = new AbortController()
    const thisRequestId = ++s.requestId
    const sessionId = s.id
    onProgress?.(sessionId)

    try {
      const body: Record<string, unknown> = { content, conversationId: convId, executionMode: pref }
      if (options?.workflowId) {
        body.workflowId = options.workflowId
      }
      if (options?.skillId) {
        body.skillId = options.skillId
      }
      if (options?.kbId) {
        body.kbId = options.kbId
      }
      if (options?.writeHitlMode) {
        body.writeHitlMode = options.writeHitlMode
      }
      // modelName：显式传（含空串清绑定）写入会话；未传则后端沿用已存值
      if (options?.modelName !== undefined && options.modelName !== null) {
        body.modelName = options.modelName
      }
      // reasoningEffort：显式传（含空串清除）写入会话；未传则后端沿用已存值
      if (options?.reasoningEffort !== undefined && options.reasoningEffort !== null) {
        body.reasoningEffort = options.reasoningEffort
      }
      if (options?.imageUrls?.length) body.imageUrls = options.imageUrls
      // 个人规则（soul）：用户级常量随请求透传，非单次发送选项，不入 SendOptions
      const personalRules = useAuthStore().user?.personalRules?.trim()
      if (personalRules) {
        body.personalRules = personalRules
      }

      const response = await fetch(`${API_BASE()}/api/chat/stream`, {
        method: 'POST',
        headers: { ...streamHeaders(convId), Accept: 'text/event-stream' },
        body: JSON.stringify(body),
        signal: s.abort.signal,
      })

      await throwIfNotEventStream(response)

      await consumeChatSseStream(s, response, sseHooks, {
        onMeta: (meta) => {
          if (meta.type === 'conversation' && meta.id) {
            onConversationMeta?.(sessionId, meta.id)
          }
          if (meta.type === 'sandbox_session' && meta.active !== false) {
            const cid = meta.conversationId || sessionId
            if (cid) {
              onSandboxSession?.(sessionId, cid)
              requestSandboxWorkspaceRefresh(cid, 'skills', true)
            }
          }
          if (meta.type === 'title' && meta.conversationId && meta.title) {
            onConversationTitle?.(meta.conversationId, meta.title)
          }
        },
      })
    } catch (err: unknown) {
      if (
        onStaleConversation
        && isConversationNotFoundError(err)
        && s.messages.length >= 2
        && s.messages[s.messages.length - 1]?.role === 'assistant'
        && s.messages[s.messages.length - 2]?.role === 'user'
      ) {
        s.messages.pop()
        s.messages.pop()
        try {
          const newConvId = await onStaleConversation()
          if (newConvId && newConvId !== convId) {
            switchTo(newConvId)
            return send(content, newConvId, options)
          }
        } catch (recoverErr) {
          applyStreamError(s.messages, recoverErr)
        }
      } else {
        applyStreamError(s.messages, err)
      }
      if (isAbortError(err) && !isPageUnloading()) {
        // 用户主动停止（stop()）：abort 前在途 chunk 会把 status 从 interrupted 改回 streaming，
        // 而 stop() 已 ++requestId 使 finally 失效，此处兜底落回 interrupted 并立即持久化
        const last = s.messages[s.messages.length - 1]
        if (last?.role === 'assistant' && last.status === 'streaming') {
          last.status = 'interrupted'
          stampTimelineEnded(last)
          flushAssistantMessageBump(s)
        }
        return
      }
      if (isAbortError(err) || isPageUnloading()) {
        return
      }
    } finally {
      if (thisRequestId === s.requestId) {
        s.loading = false
        const last = s.messages[s.messages.length - 1]
        const aborted = s.abort?.signal.aborted ?? false
        if (last?.role === 'assistant' && last.status === 'streaming' && !aborted && !isPageUnloading()) {
          hydrateStreamError(last)
          last.status = last.streamError ? 'failed' : 'completed'
          stampTimelineEnded(last)
        }
        if (last?.role === 'assistant' && last.status === 'completed') {
          stampTimelineEnded(last)
          // 消息级终态收口：completed 到达时若仍有 running 步（done 快照在途丢失），
          // 统一落定，避免历史已完成消息的耗时仍在实时增长。
          if (last.steps?.length && hasActiveStep(last.steps)) {
            last.steps = settleRunningSteps(last.steps, last.timelineEndedAt ?? Date.now())
          }
          normalizeRestoredInterleavedContent(last)
          notifyCompletedIfNeeded(sessionId, last)
          clearActiveGenerationIfMatch(sessionId)
          s.generationId = undefined
        }
        onSessionEnd?.(sessionId)
      }
    }
  }

  async function cancelActiveGenerationForSession(s: SessionState): Promise<void> {
    const stored = loadActiveGeneration()
    const generationId = s.generationId
      ?? (stored?.conversationId === s.id ? stored.generationId : undefined)
    if (!generationId) return
    try {
      await fetch(`${API_BASE()}/api/generations/${generationId}/cancel`, {
        method: 'POST',
        headers: apiHeaders(),
      })
    } catch { /* fire and forget */ }
    clearActiveGenerationIfMatch(s.id)
    s.generationId = undefined
  }

  /** 单独取消一次 spawn_subagent（非整轮停止） */
  /**
   * 单独取消一次运行中 run（spawn_subagent 或 worker，统一走 subagents/{id}/cancel）。
   * @param runId 后端注册的 runId（subagent-* 前缀会被剥离）
   * @param stepId 可选：时间线 step.id（worker-{taskId}），用于乐观更新匹配；缺省按 subagent-{runId}
   */
  async function cancelSpawnSubagent(runId: string, stepId?: string): Promise<void> {
    const s = activeSession.value
    if (!s || !runId?.trim()) return
    const stored = loadActiveGeneration()
    const generationId = s.generationId
      ?? (stored?.conversationId === s.id ? stored.generationId : undefined)
    if (!generationId) return
    const id = runId.trim().startsWith('subagent-')
      ? runId.trim().slice('subagent-'.length)
      : runId.trim()
    const targetStepId = stepId?.trim() || `subagent-${id}`
    // 乐观：切 lifecycle + after 文案（与后端 SpawnSubagentLabels.afterCancel 一致）；SSE 终态会覆盖
    for (const msg of s.messages) {
      if (!msg.steps?.length) continue
      const idx = msg.steps.findIndex(st => st.id === targetStepId)
      if (idx < 0) continue
      const prev = msg.steps[idx]
      msg.steps[idx] = {
        ...prev,
        lifecycle: 'paused',
        summary: {
          before: prev.summary?.before,
          active: undefined,
          after: prev.summary?.after?.trim() || '已取消',
        },
        endedAt: prev.endedAt ?? Date.now(),
      }
      break
    }
    await fetch(
      `${API_BASE()}/api/generations/${generationId}/subagents/${encodeURIComponent(id)}/cancel`,
      {
        method: 'POST',
        headers: apiHeaders(),
      },
    )
  }

  /** 单独取消一次可取消沙箱工具（step.id = tool-sandbox__*@…） */
  async function cancelCancellableTool(stepId: string): Promise<void> {
    const s = activeSession.value
    if (!s || !stepId?.trim()) return
    const stored = loadActiveGeneration()
    const generationId = s.generationId
      ?? (stored?.conversationId === s.id ? stored.generationId : undefined)
    if (!generationId) return
    await fetch(
      `${API_BASE()}/api/generations/${generationId}/tools/${encodeURIComponent(stepId.trim())}/cancel`,
      {
        method: 'POST',
        headers: apiHeaders(),
      },
    )
  }

  async function resume(conversationId: string, resumeMessageId: string): Promise<void> {
    ensureActive(conversationId)
    const s = activeSession.value ?? getOrCreateSession(conversationId)
    if (s.loading) return

    const target = s.messages.find(m => m.id === resumeMessageId)
    if (!target || target.role !== 'assistant') return

    // 流式中 bumpAssistantMessage 会用浅拷贝替换 last 对象引用，闭包 target 会失效，
    // catch/finally 的终态判断须按 resumeMessageId 重查最新对象（见 reconnectStream 同款注释）。
    const resolveTarget = (): ChatMessage =>
      s.messages.find(m => m.id === resumeMessageId && m.role === 'assistant') ?? target

    const planRunResume = target.steps?.some(
      step => step.id.startsWith('node-') && step.lifecycle === 'paused',
    )
    const executionRestart = !planRunResume
      && resolveResumeMode(target) === 'regenerate'
      && isExecutionRestartMessage(target)
    const reactRestart = false
    if (planRunResume) {
      target.content = ''
      target.reasoning = ''
      target.contentBlocks = undefined
      if (target.steps?.length) {
        target.steps = reactivatePausedPlanHitlNodes(target.steps)
        target.steps = reactivatePausedStepsForResume(target.steps)
      }
    } else if (executionRestart) {
      target.content = ''
      target.reasoning = ''
      target.contentBlocks = undefined
      setPendingHitlConfirmations(target, undefined)
      if (target.steps?.length) {
        target.steps = pauseRunningWorkflowNodes(target.steps)
        // intent 保留：续跑重新识别后由 SSE 覆盖（shouldIgnoreResumeStepReplay 忽略 pending/running 回退）
      }
    } else if (target.steps?.length) {
      // ReAct 续跑（reactRestart/checkpoint）：后端对复用 id 的步重放 running→done。
      // 暂停期被乐观标「已取消/已暂停」（paused + after 非空）的步在前端是 cancel-terminal 硬终态，
      // resolveMergedLifecycle 会挡住后端重放的 running/done → 卡死。恢复时统一重置这些步：
      // 解除终态保护（回 pending、清 after）、清旧半截 reasoning，让重放从空白干净落地。
      target.steps = resetStepsForReactResume(target.steps)
      // 与后端 truncateToLastCompleteThink 对齐：丢掉截断点之后的正文块，避免错位/重放重复
      target.contentBlocks = pruneContentBlocksForReactResume(target.contentBlocks, target.steps)
      // content 与 blocks 同 SSOT，避免裁块后 content 仍含半截/将被重放的正文
      target.content = joinedContentBlocks(target.contentBlocks)
      clearSegmentIdRemap(target.id)
      // 消息级 reasoning 同样残留旧流（综合分析等 step_delta(reasoning) 会经 appendChunk 叠加到
      // lastMsg.reasoning），一并清空，避免旧（英文）与新（中文）互相覆盖。
      target.reasoning = ''
    }
    stripPlanDrawerLeakFromMessage(target)
    if (executionRestart || planRunResume) bumpAssistantMessage(s)

    s.loading = true
    target.status = 'streaming'
    s.abort = new AbortController()
    const thisRequestId = ++s.requestId
    onProgress?.(conversationId)

    const resumeAtMs = Date.now()
    try {
      await cancelActiveGenerationForSession(s)
      const response = await fetch(`${API_BASE()}/api/chat/stream`, {
        method: 'POST',
        headers: { ...streamHeaders(conversationId), Accept: 'text/event-stream' },
        body: JSON.stringify({
          conversationId,
          resumeMessageId,
          writeHitlMode: getWriteHitlMode(conversationId),
        }),
        signal: s.abort.signal,
      })

      await throwIfHttpError(response)
      await throwIfNotEventStream(response)

      await consumeChatSseStream(s, response, sseHooks, { resume: true, reactRestart, resumeAtMs })
    } catch (err: unknown) {
      applyStreamError(s.messages, err)
      const current = resolveTarget()
      if (current.status === 'streaming' && !isPageUnloading()) {
        // AbortError 分支同样兜底：stop() 已 ++requestId 使 finally 失效，
        // abort 前在途 chunk 会把 interrupted 改回 streaming，此处统一落终态
        current.status = !isAbortError(err) && current.streamError ? 'failed' : 'interrupted'
        stampTimelineEnded(current)
        flushAssistantMessageBump(s)
      }
    } finally {
      if (thisRequestId === s.requestId) {
        s.loading = false
        const current = resolveTarget()
        const endStatus = current.status as ChatMessage['status']
        if (endStatus === 'streaming') {
          hydrateStreamError(current)
          current.status = current.streamError ? 'failed' : 'interrupted'
        } else if (endStatus === 'completed') {
          normalizeRestoredInterleavedContent(current)
          notifyCompletedIfNeeded(conversationId, current)
          clearActiveGenerationIfMatch(conversationId)
          s.generationId = undefined
        }
        onSessionEnd?.(conversationId)
      }
    }
  }

  async function reconnectStream(
    generationId: string,
    afterSeq: number,
    conversationId: string,
  ): Promise<void> {
    // 后台续连：不抢占用户已切走的会话 DOM；仅无活跃会话或正看本会话时 ensureActive
    const s = getOrCreateSession(conversationId)
    if (!activeId.value || activeId.value === conversationId) {
      ensureActive(conversationId)
    }
    if (s.loading) return

    const active = loadActiveGeneration()
    const messageId = active?.messageId

    let target = messageId
      ? s.messages.find(m => m.id === messageId && m.role === 'assistant')
      : s.messages[s.messages.length - 1]

    if (!target || target.role !== 'assistant') {
      target = { role: 'assistant', content: '', reasoning: '', steps: [], status: 'streaming', id: messageId }
      s.messages.push(target)
    }

    // 流式中 bumpAssistantMessage 用浅拷贝替换最后一条对象引用，闭包捕获的 target 会失效；
    // 终态判断必须按 messageId 重查 s.messages 里当前对象，否则 completed 落到新拷贝而
    // finally 读到旧引用的 streaming，误标 interrupted 且不清 active 锚点（重生成又被拒）。
    const resolveTarget = (): ChatMessage =>
      (messageId
        ? s.messages.find(m => m.id === messageId && m.role === 'assistant')
        : s.messages[s.messages.length - 1]) ?? target

    s.loading = true
    target.status = 'streaming'
    stampTimelineStarted(target)
    s.abort = new AbortController()
    const thisRequestId = ++s.requestId
    onProgress?.(conversationId)

    try {
      const response = await fetch(
        `${API_BASE()}/api/chat/stream/${generationId}?afterSeq=${afterSeq}`,
        { headers: { ...streamHeaders(conversationId), Accept: 'text/event-stream' }, signal: s.abort.signal },
      )

      if (response.status === 410) {
        clearActiveGenerationIfMatch(conversationId)
        s.generationId = undefined
        target.status = 'interrupted'
        stampTimelineEnded(target)
        return
      }

      if (!response.ok) await throwIfHttpError(response)

      await consumeChatSseStream(s, response, sseHooks, { resume: true })
    } catch (err: unknown) {
      const current = resolveTarget()
      if (err instanceof DOMException && err.name === 'AbortError') {
        if (current.status === 'streaming') {
          current.status = 'interrupted'
          stampTimelineEnded(current)
        }
        return
      }
      applyStreamError(s.messages, err)
      if (current.status === 'streaming') {
        current.status = current.streamError ? 'failed' : 'interrupted'
        stampTimelineEnded(current)
      }
    } finally {
      if (thisRequestId === s.requestId) {
        s.loading = false
        // 正常结束必然收到 doneMeta 终态；若流结束仍停留在 streaming，说明 SSE 异常中断
        // （未收到终态），标 interrupted 交 tryAutoReconnect hydrate/用户重新生成恢复，
        // 勿乐观标 completed，避免「后端仍在跑/已终态」被前端误判为完成而丢失续连锚点
        const current = resolveTarget()
        const endStatus = current.status as ChatMessage['status']
        if (endStatus === 'streaming') {
          current.status = 'interrupted'
          stampTimelineEnded(current)
        } else if (endStatus === 'completed' || endStatus === 'interrupted' || endStatus === 'failed') {
          stampTimelineEnded(current)
        }
        if (endStatus === 'completed') {
          normalizeRestoredInterleavedContent(current)
          notifyCompletedIfNeeded(conversationId, current)
          clearActiveGenerationIfMatch(conversationId)
          s.generationId = undefined
        }
        onSessionEnd?.(conversationId)
      }
    }
  }

  async function stop(): Promise<void> {
    const s = activeSession.value
    if (!s) return

    // 先本地落终态 + 中断连接，再异步 cancel：cancel 响应慢会阻塞后续步骤，
    // 且 stop() 已 ++requestId 使 send/resume/reconnect 的 finally 失效，终态必须就地写死
    s.requestId++
    const last = s.messages[s.messages.length - 1]
    if (last?.role === 'assistant') {
      if (last.steps?.length) {
        last.steps = pauseRunningWorkflowNodes(last.steps)
      }
      stripPlanDrawerLeakFromMessage(last)
      if (last.status === 'streaming' || !last.status) {
        last.status = 'interrupted'
      }
      stampTimelineEnded(last)
    }
    s.abort?.abort()
    s.loading = false
    flushAssistantMessageBump(s)

    const stored = loadActiveGeneration()
    const generationId = s.generationId
      ?? (stored?.conversationId === s.id ? stored.generationId : undefined)
    if (generationId) {
      void fetch(`${API_BASE()}/api/generations/${generationId}/cancel`, {
        method: 'POST',
        headers: apiHeaders(),
      }).catch(() => { /* fire and forget */ })
    }
    if (stored?.conversationId === s.id) {
      clearActiveGenerationIfMatch(s.id)
    }
    s.generationId = undefined
    onProgress?.(s.id)
  }

  function clearSession(): void {
    const s = activeSession.value
    if (!s) return
    s.messages = []
    s.containerEl.innerHTML = ''
  }

  function getMessages(id: string): ChatMessage[] {
    return getOrCreateSession(id).messages
  }

  function setMessages(id: string, msgs: ChatMessage[]): void {
    getOrCreateSession(id).messages = msgs
  }

  function migrateSession(fromId: string, toId: string): void {
    if (!fromId || !toId || fromId === toId) return
    const from = sessions.get(fromId)
    if (!from) return
    const to = getOrCreateSession(toId)
    if (!to.messages.length && from.messages.length) {
      to.messages = from.messages
    }
    if (activeId.value === fromId) activeId.value = toId
    sessions.delete(fromId)
  }

  function destroySession(id: string): void {
    const s = sessions.get(id)
    if (s) {
      s.abort?.abort()
      s.containerEl.remove()
      sessions.delete(id)
    }
    if (activeId.value === id) activeId.value = null
  }

  function applyHitlDecision(token: string, approved: boolean): void {
    const s = activeSession.value
    if (!s) return
    for (let i = s.messages.length - 1; i >= 0; i--) {
      const msg = s.messages[i]
      if (msg.role !== 'assistant' || !msg.steps?.length) continue
      const next = applyHitlDecisionToSteps(
        msg.steps,
        token,
        approved,
        getPendingHitlConfirmations(msg),
      )
      if (next !== msg.steps) {
        msg.steps = next
        const remaining = removePendingHitlConfirmationList(getPendingHitlConfirmations(msg), token)
        setPendingHitlConfirmations(msg, remaining.length ? remaining : undefined)
        bumpAssistantMessage(s)
        onProgress?.(s.id)
        return
      }
    }
  }

  function applyRecoveryDecision(token: string, action: 'retry' | 'terminate' | 'skip'): void {
    const s = activeSession.value
    if (!s) return
    for (let i = s.messages.length - 1; i >= 0; i--) {
      const msg = s.messages[i]
      if (msg.role !== 'assistant' || !msg.steps?.length) continue
      const next = applyRecoveryDecisionToSteps(msg.steps, token, action)
      if (next !== msg.steps) {
        msg.steps = next
        onProgress?.(s.id)
        return
      }
    }
  }

  return {
    messages, streamRevision, loading, activeContainer, generationId,
    switchTo, clearActive, detachActive, ensureActive, send, sendInBackground, resume, reconnectStream, stop, clearSession,
    cancelSpawnSubagent,
    cancelCancellableTool,
    getMessages, setMessages, destroySession, migrateSession,
    mountContainer, unmountContainer, getOrCreate: getOrCreateSession, applyHitlDecision, applyRecoveryDecision,
  }
}
