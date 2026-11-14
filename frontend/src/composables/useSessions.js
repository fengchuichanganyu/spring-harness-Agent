/**
 * useSessions composable
 * 多会话管理：创建、切换、删除、重命名会话，localStorage 持久化
 * 隐私保护：会话自动过期清理（默认 30 天），存储溢出时提示用户
 */
import { ref, computed, watch } from 'vue'
import { normalizeSessionScope, SESSION_SCOPE_SCHEMA } from '../utils/paperScope.js'
import { ensureMessageIds } from '../utils/ids.js'

const LEGACY_STORAGE_KEY = 'spring-harness-sessions'
const LEGACY_CURRENT_KEY = 'spring-harness-current-session'

/** 会话过期时间（毫秒），默认 30 天。可通过 window.SESSION_EXPIRY_DAYS 覆盖 */
const EXPIRY_DAYS = window.SESSION_EXPIRY_DAYS || 30
const EXPIRY_MS = EXPIRY_DAYS * 24 * 60 * 60 * 1000

/** 生成唯一会话 ID */
function generateId() {
  return 'session-' + Date.now() + '-' + Math.random().toString(36).substr(2, 9)
}

/** 新会话从空白开始，示例和说明由输入区域负责展示。 */
function defaultMessages() {
  return []
}

/** 从 localStorage 加载会话，并自动清理过期会话 */
function loadSessions(storageKey, scope) {
  try {
    const saved = localStorage.getItem(storageKey)
    if (saved) {
      const sessions = JSON.parse(saved)
      if (Array.isArray(sessions) && sessions.length > 0) {
        // 过滤掉过期会话（超过 EXPIRY_DAYS 天未更新）
        const now = Date.now()
        const valid = sessions.filter(s => {
          const lastUpdate = s.updatedAt || s.createdAt || now
          return (now - lastUpdate) < EXPIRY_MS
        })
        const expiredCount = sessions.length - valid.length
        if (expiredCount > 0) {
          console.info(`[隐私保护] 已自动清理 ${expiredCount} 个超过 ${EXPIRY_DAYS} 天未更新的会话`)
        }
        if (valid.length > 0) {
          const prepared = valid.map(session => ({
            ...session,
            messages: ensureMessageIds(
              Array.isArray(session.messages) ? session.messages : [],
              session.id
            )
          }))
          return scope === 'unified' ? prepared.map(normalizeSessionScope) : prepared
        }
      }
    }
  } catch (e) {
    console.error('加载会话失败', e)
  }
  // 默认创建一个会话
  const defaultSession = {
    id: generateId(),
    title: '新对话',
    messages: defaultMessages(),
    paperScope: 'AUTO',
    scopeSchemaVersion: SESSION_SCOPE_SCHEMA,
    scopeSource: 'default',
    scopeNeedsConfirmation: false,
    createdAt: Date.now(),
    updatedAt: Date.now()
  }
  return [defaultSession]
}

/** 从 localStorage 加载当前会话 ID */
function loadCurrentSessionId(sessions, currentKey) {
  try {
    const saved = localStorage.getItem(currentKey)
    if (saved && sessions.find(s => s.id === saved)) {
      return saved
    }
  } catch (e) { /* ignore */ }
  return sessions[0]?.id
}

export function useSessions(scope = 'legacy') {
  const storageKey = scope === 'legacy' ? LEGACY_STORAGE_KEY : `spring-harness-sessions-${scope}`
  const currentKey = scope === 'legacy' ? LEGACY_CURRENT_KEY : `spring-harness-current-session-${scope}`
  // ==================== 状态 ====================
  const sessions = ref(loadSessions(storageKey, scope))
  const currentSessionId = ref(loadCurrentSessionId(sessions.value, currentKey))
  let quotaWarningShown = false

  // ==================== 计算属性 ====================
  const currentSession = computed(() => {
    return sessions.value.find(s => s.id === currentSessionId.value)
  })

  const currentMessages = computed({
    get() {
      return currentSession.value?.messages || []
    },
    set(messages) {
      if (currentSession.value) {
        currentSession.value.messages = messages
        currentSession.value.updatedAt = Date.now()
        // 自动更新会话标题（取第一条用户消息）
        const firstUserMsg = messages.find(m => m.role === 'user')
        if (firstUserMsg && currentSession.value.title === '新对话') {
          currentSession.value.title = firstUserMsg.content.substring(0, 20) + (firstUserMsg.content.length > 20 ? '...' : '')
        }
      }
    }
  })

  // ==================== 操作 ====================

  /** 创建新会话 */
  function createSession() {
    const newSession = {
      id: generateId(),
      title: '新对话',
      messages: defaultMessages(),
      paperScope: 'AUTO',
      scopeSchemaVersion: SESSION_SCOPE_SCHEMA,
      scopeSource: 'default',
      scopeNeedsConfirmation: false,
      createdAt: Date.now(),
      updatedAt: Date.now()
    }
    sessions.value.unshift(newSession)
    currentSessionId.value = newSession.id
    return newSession
  }

  /** 切换会话 */
  function switchSession(id) {
    if (sessions.value.find(s => s.id === id)) {
      currentSessionId.value = id
    }
  }

  /** 删除会话 */
  function deleteSession(id) {
    const index = sessions.value.findIndex(s => s.id === id)
    if (index === -1) return

    sessions.value.splice(index, 1)

    // 如果删除的是当前会话，切换到第一个会话
    if (currentSessionId.value === id) {
      if (sessions.value.length > 0) {
        currentSessionId.value = sessions.value[0].id
      } else {
        // 所有会话都被删除，创建一个新的
        createSession()
      }
    }
  }

  /** 重命名会话 */
  function renameSession(id, title) {
    const session = sessions.value.find(s => s.id === id)
    if (session) {
      session.title = title || '新对话'
      session.updatedAt = Date.now()
    }
  }

  /** 清空当前会话消息 */
  function clearCurrentSession() {
    if (currentSession.value) {
      currentSession.value.messages = defaultMessages()
      currentSession.value.title = '新对话'
      currentSession.value.updatedAt = Date.now()
    }
  }

  // ==================== 持久化 ====================

  /** 保存到 localStorage */
  function saveSessions() {
    try {
      for (const session of sessions.value) {
        if (session.title === '新对话') {
          const first = session.messages.find(m => m.role === 'user' && m.content)
          if (first) session.title = first.content.slice(0, 24) + (first.content.length > 24 ? '…' : '')
        }
      }
      // 简化消息，只保存必要字段
      const simplified = sessions.value.map(s => ({
        ...s,
        messages: s.messages.map(m => ({
          id: m.id || '',
          role: m.role,
          content: m.content,
          error: m.error || false,
          tokenUsage: m.tokenUsage || null,
          llmCallCount: m.llmCallCount || 0
          ,executionSummary: m.executionSummary || null
          ,unified: m.unified || false
          ,trace: m.trace || []
          ,evidence: m.evidence || []
          ,verified: m.verified ?? null
          ,citationSourceVerified: m.citationSourceVerified ?? null
          ,researchStatus: m.researchStatus || null
          ,paperScopeSnapshot: m.paperScopeSnapshot || null
          ,sourceVerification: m.sourceVerification || null
        }))
      }))
      localStorage.setItem(storageKey, JSON.stringify(simplified))
      localStorage.setItem(currentKey, currentSessionId.value)
      quotaWarningShown = false
    } catch (e) {
      console.error('保存会话失败', e)
      if (e.name === 'QuotaExceededError') {
        // Storage pressure must never silently delete a user's prior conversation.
        console.error('[存储溢出] localStorage 已满；当前变更未保存，历史会话仍保留。')
        if (!quotaWarningShown) {
          quotaWarningShown = true
          alert('浏览器存储空间已满，当前聊天记录可能无法在刷新后恢复。请先导出重要会话，再手动删除不需要的会话。')
        }
      }
    }
  }

  // 监听会话变化，自动保存
  watch(sessions, () => {
    saveSessions()
  }, { deep: true })

  watch(currentSessionId, () => {
    saveSessions()
  })

  // ==================== 返回 ====================
  return {
    // 状态
    sessions,
    currentSessionId,
    currentSession,
    currentMessages,
    // 操作
    createSession,
    switchSession,
    deleteSession,
    renameSession,
    clearCurrentSession
  }
}

export default useSessions
