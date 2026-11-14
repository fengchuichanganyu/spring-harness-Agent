<template>
  <div class="app">
    <!-- 左侧会话列表 -->
    <aside v-if="!sidebarCollapsed" class="sidebar">
      <SessionList
        :sessions="sessions"
        :currentSessionId="currentSessionId"
        @create="createSession"
        @switch="switchSession"
        @delete="deleteSession"
        @rename="renameSession"
      />
    </aside>

    <!-- 主内容区 -->
    <div class="main-content-wrapper">
    <header>
      <button class="header-btn" @click="sidebarCollapsed = !sidebarCollapsed" aria-label="切换会话侧边栏">☰</button>
      <div class="logo">AI</div>
      <h1>智能科研 Agent</h1>
      <span class="model">论文检索 · 原文证据 · 工具调用</span>
      <div class="header-actions">
        <button class="header-btn" @click="exportChat" title="导出聊天记录为 Markdown">导出</button>
        <button class="header-btn" @click="showPrivacy = true" title="隐私与数据管理（GDPR）">隐私</button>
        <button class="header-btn danger" @click="clearChat" title="清空当前会话">清空</button>
      </div>
    </header>

    <!-- 统一入口；原有模式保留在高级功能中 -->
    <div class="mode-switch">
      <div class="mode-row">
        <div class="mode-buttons">
          <button :class="{ active: mode === 'unified' }" @click="mode = 'unified'">智能科研 Agent</button>
          <details v-if="false" class="advanced-modes">
            <summary>高级功能</summary>
            <button :class="{ active: mode === 'chat' }" @click="mode = 'chat'">普通对话</button>
            <button :class="{ active: mode === 'rag' }" @click="mode = 'rag'">RAG 知识库</button>
            <button :class="{ active: mode === 'research' }" @click="mode = 'research'">科研分析</button>
            <button :class="{ active: mode === 'agent' }" @click="mode = 'agent'">ReAct Agent</button>
            <button :class="{ active: mode === 'pse' }" @click="mode = 'pse'">PSE 协作</button>
            <button :class="{ active: mode === 'task' }" @click="mode = 'task'">长时任务</button>
          </details>
        </div>
        <div class="model-select-wrap">
          <select v-model="selectedModel" class="model-select" title="选择模型（仅显示已启用的模型）">
            <option value="">默认 (qwen-plus)</option>
            <option v-for="m in models" :key="m.id" :value="m.id" :title="m.description">
              {{ m.id }}（{{ m.vendor }}）
            </option>
          </select>
          <button class="model-manage-btn" @click="showModelManager = true" title="模型管理（启用/禁用模型）">⚙️</button>
        </div>
      </div>
      <div v-if="modeHint" class="mode-hint">{{ modeHint }}</div>
    </div>

    <RagPanel v-if="mode === 'rag'" />

    <!-- 模型参数设置（仅普通对话模式显示） -->
    <ModelSettings v-if="mode === 'chat'" v-model="modelSettings" />

    <div class="content-wrapper">
    <!-- 长时任务模式：后台异步任务管理面板 -->
    <ResearchPanel v-if="mode === 'research'" />
    <LongTaskPanel v-else-if="mode === 'task'" />

    <div v-else class="main-content">
    <MessageList :messages="messages" ref="messageListRef" @regenerate="regenerate" />
    <div v-if="mode === 'unified' && scopeConfirmationRequired" role="alert" class="scope-confirmation">
      旧会话的“本轮不使用论文”可能是旧默认值，请确认本会话的论文范围。确认前继续保持不使用论文。
      <button type="button" @click="setPaperScope('AUTO')">自动使用可用论文</button>
      <button type="button" @click="setPaperScope('NONE')">继续不使用论文</button>
      <span>也可以在下方勾选论文，改为仅使用所选论文。</span>
    </div>
    <RagPanel v-if="mode === 'unified'" selection-mode :selected-ids="selectedDocIds" :scope-mode="paperScope"
              :session-id="currentSessionId" @selection-change="setPaperSelection"
              @scope-change="setPaperScope" @upload-complete="onPaperUploaded" />

    <InputArea
      v-model="input"
      :placeholder="placeholder"
      :loading="loading"
      :hint="hintText"
      :mode="mode"
      :show-examples="mode !== 'unified'"
      @send="sendMessage"
      @stop="stopGeneration"
      ref="inputAreaRef"
    />
    </div>

    <!-- 右侧 Runtime 面板：工具列表 + MCP 状态 -->
    <RuntimePanel v-if="mode !== 'unified'" />
    </div>

    <!-- 模型管理浮层 -->
    <ModelManager :visible="showModelManager" @close="showModelManager = false" @changed="loadModels" />

    <!-- 隐私管理浮层 -->
    <div v-if="showPrivacy" class="modal-overlay" @click.self="showPrivacy = false">
      <div class="modal-content privacy-modal">
        <div class="modal-header">
          <h3>隐私与数据管理</h3>
          <button class="modal-close" @click="showPrivacy = false">×</button>
        </div>
        <PrivacyPanel />
      </div>
    </div>
    </div>
  </div>
</template>

<script setup>
import { ref, computed, onMounted, watch } from 'vue'
import RuntimePanel from './components/RuntimePanel.vue'
import RagPanel from './components/RagPanel.vue'
import { resolvePaperScope, requestPaperScopeFields, applyUploadedPaper, confirmSessionScope } from './utils/paperScope'
import { createMessageId, createRequestId } from './utils/ids'
import { createRequestTracker } from './utils/requestLifecycle'
import { buildExecutionSummary } from './utils/executionSummary'
import { markInterruptedToolCalls } from './utils/messageStats'
import ResearchPanel from './components/ResearchPanel.vue'
import InputArea from './components/InputArea.vue'
import MessageList from './components/MessageList.vue'
import ModelSettings from './components/ModelSettings.vue'
import SessionList from './components/SessionList.vue'
import LongTaskPanel from './components/LongTaskPanel.vue'
import ModelManager from './components/ModelManager.vue'
import PrivacyPanel from './components/PrivacyPanel.vue'
import { useSessions } from './composables/useSessions.js'

const mode = ref('unified')
const sidebarCollapsed = ref(false)

// 各模式使用独立会话；旧 localStorage 历史只在普通对话中保留。
const sessionStores = {
  unified: useSessions('unified'),
  chat: useSessions('legacy'),
  rag: useSessions('rag'),
  research: useSessions('research'),
  agent: useSessions('agent'),
  pse: useSessions('pse'),
  task: useSessions('task')
}
const activeSessions = computed(() => sessionStores[mode.value] || sessionStores.unified)
const sessions = computed(() => activeSessions.value.sessions.value)
const currentSessionId = computed(() => activeSessions.value.currentSessionId.value)
const messages = computed(() => activeSessions.value.currentMessages.value)
const createSession = () => { if (requestTracker.activeRequest) stopGeneration(); activeSessions.value.createSession() }
const switchSession = id => { if (requestTracker.activeRequest) stopGeneration(); activeSessions.value.switchSession(id) }
const deleteSession = id => { if (requestTracker.activeRequest && id === currentSessionId.value) stopGeneration(); activeSessions.value.deleteSession(id) }
const renameSession = (id, title) => activeSessions.value.renameSession(id, title)
const clearCurrentSession = () => activeSessions.value.clearCurrentSession()

// localStorage 键名
const STORAGE_MODEL_KEY = 'spring-harness-selected-model'
const STORAGE_MODE_KEY = 'spring-harness-mode'

const selectedDocIds = ref([...(activeSessions.value.currentSession.value?.docIds || [])])
const paperScope = ref(activeSessions.value.currentSession.value?.paperScope
  || (selectedDocIds.value.length ? 'SELECTED' : 'AUTO'))
const scopeConfirmationRequired = computed(() => activeSessions.value.currentSession.value?.scopeNeedsConfirmation === true)
function setPaperSelection({ sessionId, ids, expectedIds }) {
  const session = activeSessions.value.sessions.value.find(item => item.id === sessionId)
  if (!session) return
  if (expectedIds && (session.docIds || []).join('|') !== expectedIds.join('|')) return
  const nextScope = ids.length ? 'SELECTED' : 'NONE'
  confirmSessionScope(session, nextScope, ids)
  if (sessionId === currentSessionId.value) {
    selectedDocIds.value = [...session.docIds]
    paperScope.value = nextScope
  }
}
function setPaperScope(scope) {
  const session = activeSessions.value.currentSession.value
  if (!session) return
  confirmSessionScope(session, scope, selectedDocIds.value)
  paperScope.value = scope
  selectedDocIds.value = [...session.docIds]
}
function onPaperUploaded({ sessionId, docId, retrievable }) {
  if (!retrievable || !docId) return
  const session = activeSessions.value.sessions.value.find(item => item.id === sessionId)
  if (!session) return
  const next = applyUploadedPaper(activeSessions.value.sessions.value, sessionId, docId)
  if (next) {
    if (sessionId === currentSessionId.value) selectedDocIds.value = [...next]
  }
}
watch(currentSessionId, () => {
  selectedDocIds.value = [...(activeSessions.value.currentSession.value?.docIds || [])]
  paperScope.value = activeSessions.value.currentSession.value?.paperScope
    || (selectedDocIds.value.length ? 'SELECTED' : 'AUTO')
})
watch(selectedDocIds, ids => {
  if (activeSessions.value.currentSession.value) activeSessions.value.currentSession.value.docIds = [...ids]
}, { deep: true })
watch(paperScope, scope => {
  if (activeSessions.value.currentSession.value) activeSessions.value.currentSession.value.paperScope = scope
})
const input = ref('')
const loading = ref(false)
const messageListRef = ref(null)
const inputAreaRef = ref(null)

// One active request at a time. Each request owns its controller; a late
// finisher can only clear the request that is still active.
const requestTracker = createRequestTracker({
  onChange: value => { loading.value = value }
})
// Re-generation always reads the active session, never a message from another session.
const lastUserMessage = computed(() => [...messages.value].reverse().find(msg => msg.role === 'user')?.content || '')

// 模型选择（/models 只返回已启用的模型）
const models = ref([])
const storedModel = localStorage.getItem(STORAGE_MODEL_KEY)
const selectedModel = ref(storedModel && storedModel !== 'agnes-2.0-flash' ? storedModel : 'qwen-plus')
const showModelManager = ref(false)
const showPrivacy = ref(false)

// 模型参数设置（temperature、max_tokens、top_p、systemPrompt）
const modelSettings = ref({
  temperature: 0.7,
  maxTokens: 4096,
  topP: 1.0,
  systemPrompt: ''
})

// 监听模型和模式变化，保存到 localStorage
watch(selectedModel, (val) => {
  if (val) localStorage.setItem(STORAGE_MODEL_KEY, val)
})
watch(mode, (val) => {
  localStorage.setItem(STORAGE_MODE_KEY, val)
})

async function loadModels() {
  try {
    const res = await fetch('/models')
    if (res.ok) {
      models.value = await res.json()
    }
  } catch (e) {
    console.error('加载模型列表失败', e)
  }
}

const placeholder = computed(() => {
  if (mode.value === 'unified') return '直接提问；可选论文作为检索范围，Agent 按需调用本地检索或 arXiv 搜索'
  if (mode.value === 'agent') return 'ReAct Agent：试试「现在几点？然后算123×456」「查苹果股价再算买100股多少钱」'
  if (mode.value === 'pse') return 'PSE 多 Agent：试试「帮我调研苹果公司并分析投资价值」「计算今天买100股特斯拉需要多少钱」'
  if (mode.value === 'rag') return 'RAG 模式：基于上传的文档提问，如「Spring AI 支持哪些向量库」'
  return '输入消息，Enter 发送，Shift+Enter 换行...'
})

// 导出聊天记录为 Markdown
function exportChat() {
  if (messages.value.length === 0) {
    alert('没有可导出的聊天记录')
    return
  }

  const now = new Date()
  const dateStr = now.toISOString().slice(0, 10)
  const timeStr = now.toTimeString().slice(0, 8).replace(/:/g, '-')

  let markdown = `# 聊天记录导出\n\n`
  markdown += `> 导出时间：${now.toLocaleString('zh-CN')}\n`
  markdown += `> 消息数量：${messages.value.length}\n\n`
  markdown += `---\n\n`

  for (const msg of messages.value) {
    const role = msg.role === 'user' ? '🧑 用户' : '🤖 AI'
    markdown += `## ${role}\n\n`
    if (msg.content) {
      markdown += `${msg.content}\n\n`
    }
    // Token 用量
    if (msg.tokenUsage) {
      markdown += `> Token: 输入 ${msg.tokenUsage.promptTokens} / 输出 ${msg.tokenUsage.completionTokens} / 总计 ${msg.tokenUsage.totalTokens}`
      if (msg.llmCallCount) {
        markdown += ` | LLM 调用 ${msg.llmCallCount} 次`
      }
      markdown += `\n\n`
    }
    markdown += `---\n\n`
  }

  // 下载文件
  const blob = new Blob([markdown], { type: 'text/markdown;charset=utf-8' })
  const url = URL.createObjectURL(blob)
  const a = document.createElement('a')
  a.href = url
  a.download = `chat-export-${dateStr}-${timeStr}.md`
  document.body.appendChild(a)
  a.click()
  document.body.removeChild(a)
  URL.revokeObjectURL(url)
}

// 清空聊天记录
function clearChat() {
  if (messages.value.length === 0) return
  if (!confirm('确定要清空当前会话的聊天记录吗？此操作不可撤销。')) return
  clearCurrentSession()
}

const hintText = computed(() => {
  if (mode.value === 'unified') return '直接提问；可选论文作为检索范围，Agent 按需调用本地检索或 arXiv 搜索'
  if (mode.value === 'agent') return 'ReAct 模式 · 多轮推理+工具调用 · 思考→行动→观察→再思考'
  if (mode.value === 'pse') return 'PSE 模式 · 三角色协作 · Planner 规划→Specialist 执行→Evaluator 独立评审'
  if (mode.value === 'rag') return 'RAG 模式 · 检索增强生成 · 向量检索 + Rerank 重排序 + LLM 生成'
  if (mode.value === 'task') return '长时任务 · 后台异步执行 · 不受 HTTP/SSE 超时限制'
  return '流式输出 · Vite + Vue 3 · Spring AI ChatClient'
})

const modeHint = computed(() => {
  if (mode.value === 'research') return '选择两篇已上传的 PDF，检索原文并生成带页码和 chunkId 的对比报告'
  if (mode.value === 'agent') return 'ReAct 多轮推理：思考→调用工具→观察→再思考，支持复杂任务多步分解'
  if (mode.value === 'pse') return 'PSE 三角色协作：Planner 规划分解 → Specialist 执行 → Evaluator 独立评审'
  if (mode.value === 'rag') return '上传文档后，基于知识库内容回答问题'
  if (mode.value === 'task') return '提交 PSE / ReAct / 对话任务到后台执行，3 秒自动刷新状态，长任务不阻塞页面'
  return ''
})

onMounted(() => {
  inputAreaRef.value?.focus()
  loadModels()
})

// ==================== 停止生成 ====================

/** 停止当前生成 */
function stopGeneration() {
  const request = requestTracker.cancelActive()
  if (request && request.mode === 'unified') {
    fetch(`/api/assistant/agent/cancel/${request.requestId}`, { method: 'POST' }).catch(() => {})
  }
}

// ==================== 重新生成 ====================

/** 重新生成上一条回答 */
function regenerate() {
  if (requestTracker.activeRequest || !lastUserMessage.value) return
  const question = lastUserMessage.value
  // Replace the previous turn so it is not duplicated in the model history.
  if (messages.value.length > 0 && messages.value[messages.value.length - 1].role === 'ai') {
    messages.value.pop()
  }
  if (messages.value.length > 0 && messages.value[messages.value.length - 1].role === 'user') {
    messages.value.pop()
  }
  input.value = question
  sendMessage()
}

// ==================== 构建历史消息参数 ====================

/** 构建历史消息 JSON 字符串（用于多轮对话上下文） */
function historyParam() {
  // 只取最近的 10 条消息（不含当前正在生成的），避免 token 过多
  const history = messages.value.slice(-11, -1)
  if (history.length === 0) return ''
  const simplified = history.map(msg => ({
    role: msg.role === 'ai' ? 'assistant' : 'user',
    content: msg.content || ''
  })).filter(m => m.content)
  return '&messages=' + encodeURIComponent(JSON.stringify(simplified))
}

function scrollToBottom() {
  messageListRef.value?.scrollToBottom()
}

// ==================== 发送消息 ====================

// 构建 model 查询参数（选中模型时附加到 URL）
function modelParam() {
  let params = '&model=' + encodeURIComponent(selectedModel.value || 'qwen-plus')
  // 添加模型参数（仅普通对话模式）
  if (mode.value === 'chat' && modelSettings.value) {
    params += '&temperature=' + modelSettings.value.temperature
    params += '&maxTokens=' + modelSettings.value.maxTokens
    params += '&topP=' + modelSettings.value.topP
    if (modelSettings.value.systemPrompt && modelSettings.value.systemPrompt.trim()) {
      params += '&systemPrompt=' + encodeURIComponent(modelSettings.value.systemPrompt)
    }
  }
  return params
}

async function sendMessage() {
  const text = input.value.trim()
  if (!text || requestTracker.activeRequest) return

  const request = requestTracker.begin(createRequestId(), new AbortController(), { mode: mode.value })
  messages.value.push({ role: 'user', content: text, id: createMessageId() })
  input.value = ''

  let aiMsg = {
    id: createMessageId(),
    role: 'ai',
    content: '',
    error: false,
    toolCalls: [],
    // ReAct Agent 流式状态
    currentThought: '',
    currentToolCalls: [],
    iterations: 0,
    streaming: false,
    // PSE 协作状态
    pseSteps: [],
    pseTasks: [],
    pseStatus: '',
    // Token 统计
    tokenUsage: null,
    llmCallCount: 0,
    executionSummary: null
  }
  aiMsg.unified = mode.value === 'unified'
  aiMsg.trace = []
  aiMsg.evidence = []
  aiMsg.agentStatus = '等待响应'
  messages.value.push(aiMsg)
  // 关键：push 到响应式数组后，重新获取 Proxy 引用，否则修改原始对象不会触发视图更新
  aiMsg = messages.value[messages.value.length - 1]
  scrollToBottom()

  try {
    if (mode.value === 'unified') {
      await sendUnified(text, aiMsg, request)
    } else if (mode.value === 'agent') {
      await sendAgent(text, aiMsg, request)
    } else if (mode.value === 'pse') {
      await sendPse(text, aiMsg, request)
    } else if (mode.value === 'rag') {
      await sendRag(text, aiMsg, request)
    } else {
      await sendStream(text, aiMsg, request)
    }
    if (!aiMsg.content && !aiMsg.error) {
      aiMsg.content = '(无返回内容)'
    }
  } catch (err) {
    if (err.name === 'AbortError') {
      // 用户主动停止：未完成的工具调用记为中断，不计成功或失败
      markInterruptedToolCalls(aiMsg.trace)
      aiMsg.content = aiMsg.content || '(已停止生成)'
      aiMsg.agentStatus = '已停止'
    } else {
      aiMsg.error = true
      aiMsg.agentStatus = '执行失败'
      // A request-level failure is not proof that the running tool itself failed.
      markInterruptedToolCalls(aiMsg.trace)
      if (err.message === 'Failed to fetch' || err.name === 'TypeError') {
        aiMsg.content = '无法连接后端服务。请检查 Vite 代理配置和 Spring Boot 健康状态。'
      } else {
        aiMsg.content = '请求失败：' + err.message
      }
    }
  } finally {
    // Only the request that is still active may clear shared state.
    if (requestTracker.finish(request)) inputAreaRef.value?.focus()
  }
}

async function sendUnified(text, aiMsg, request) {
  const scopeAtSend = paperScope.value
  const idsAtSend = [...selectedDocIds.value]
  const sessionAtSend = currentSessionId.value
  const history = messages.value.slice(0, -2).slice(-10)
    .filter(item => item.content && (item.role === 'user' || item.role === 'ai'))
    .map(item => ({ role: item.role === 'ai' ? 'assistant' : 'user',
      content: item.content.length <= 2000 ? item.content
        : item.content.slice(0, 1200) + '\n[中间内容省略，历史不是本轮证据]\n' + item.content.slice(-750) }))
  // Resolve before the first network await. Later UI changes cannot alter this turn.
  const resourcesResponse = await fetch('/rag/papers/resources', { signal: request.controller.signal })
  if (!resourcesResponse.ok) throw new Error('无法确认论文资源范围：HTTP ' + resourcesResponse.status)
  const resources = await resourcesResponse.json()
  const scopeSnapshot = resolvePaperScope(scopeAtSend, idsAtSend, resources)
  if (currentSessionId.value !== sessionAtSend) throw new Error('发送期间已切换会话，请在当前会话重新发送')
  return sendAgent(text, aiMsg, request, '/api/assistant/agent/stream', {
    method: 'POST',
    body: { question: text, ...requestPaperScopeFields(scopeSnapshot),
      model: selectedModel.value, history }
  })
}
// RAG 模式：非流式，基于知识库检索增强
async function sendRag(text, aiMsg, request) {
  const response = await fetch('/chat/rag?message=' + encodeURIComponent(text) + modelParam(), {
    method: 'GET',
    signal: request.controller.signal
  })
  if (!response.ok) {
    const errText = await response.text()
    throw new Error('HTTP ' + response.status + ' - ' + errText.substring(0, 200))
  }
  const data = await response.json()
  aiMsg.content = data.answer || ''
  scrollToBottom()
}

// ReAct Agent 模式：SSE 流式输出，实时展示思考过程和工具调用
async function sendAgent(text, aiMsg, request, scopedUrl = null, requestOptions = {}) {
  aiMsg.reactSteps = []
  aiMsg.iterations = 0
  aiMsg.currentThought = ''
  aiMsg.currentToolCalls = []

  const response = await fetch(scopedUrl || '/chat/agent/react/stream?message=' + encodeURIComponent(text) + modelParam(), {
    method: requestOptions.method || 'GET',
    headers: { Accept: 'text/event-stream', ...(requestOptions.body ? { 'Content-Type': 'application/json' } : {}), 'X-Request-Id': request.requestId },
    body: requestOptions.body ? JSON.stringify(requestOptions.body) : undefined,
    signal: request.controller.signal
  })
  if (!response.ok) {
    const errText = await response.text()
    let details = errText
    try { details = JSON.parse(errText).error || errText } catch { /* HTTP text */ }
    throw new Error('HTTP ' + response.status + ' - ' + details.substring(0, 200))
  }

  const reader = response.body.getReader()
  const decoder = new TextDecoder()
  let buffer = ''
  let finalAnswer = ''
  let completed = false
  let allSteps = []

  while (true) {
    const { done, value } = await reader.read()
    if (done) break

    buffer += decoder.decode(value, { stream: true })
    const events = buffer.split('\n\n')
    buffer = events.pop() || ''

    for (const event of events) {
      const lines = event.split('\n')
      const dataLines = []
      for (const line of lines) {
        if (line.startsWith('data:')) {
          let token = line.slice(5)
          if (token.startsWith(' ')) token = token.slice(1)
          dataLines.push(token)
        }
      }
      if (dataLines.length === 0) continue

      try {
        const data = JSON.parse(dataLines.join('\n'))
        const type = data.type

        if (type === 'intent') {
          aiMsg.intent = data.content
          if (aiMsg.unified) aiMsg.agentStatus = data.content === 'GENERAL_CONCEPT'
            ? '知识解释，无需调用工具'
            : data.content === 'EXTERNAL_PAPER_SEARCH' ? '正在准备外部文献搜索'
              : data.content === 'MEMORY_QUERY' ? '正在读取长期记忆'
                : data.content === 'MEMORY_SAVE' ? '正在保存长期记忆' : '正在分析问题'
        } else if (type === 'scope') {
          aiMsg.paperScopeSnapshot = data.scope || null
        } else if (type === 'thinking') {
          if (aiMsg.unified) aiMsg.agentStatus = aiMsg.intent === 'GENERAL_CONCEPT'
            ? '知识解释，无需调用工具' : aiMsg.trace.length
              ? '正在整合证据并生成回答' : '正在分析问题'
          else if (data.content) aiMsg.currentThought = data.content
          aiMsg.iterations = data.iteration
        } else if (type === 'tool_call') {
          if (data.toolCall && data.toolCall.name) {
            if (aiMsg.unified) aiMsg.agentStatus = data.toolCall.name === 'search_papers'
              ? '正在检索本地论文' : data.toolCall.name === 'remember'
                ? '正在保存长期记忆' : data.toolCall.name === 'recall_memory'
                  ? '正在读取长期记忆' : '正在调用外部论文搜索'
            if (aiMsg.unified) aiMsg.trace.push({ callId: data.toolCall.callId,
              name: data.toolCall.name, status: 'running', output: '' })
            aiMsg.currentToolCalls.push({
              callId: data.toolCall.callId,
              name: data.toolCall.name,
              input: data.toolCall.input,
              output: null,
              durationMs: 0,
              status: 'running'
            })
          }
        } else if (type === 'tool_result') {
          if (data.toolCall && data.toolCall.name) {
            if (aiMsg.unified) aiMsg.agentStatus = '工具执行完成'
            if (aiMsg.unified) {
              const trace = aiMsg.trace.findLast(item => item.status === 'running' &&
                (data.toolCall.callId ? item.callId === data.toolCall.callId : item.name === data.toolCall.name))
              if (trace) Object.assign(trace, { status: 'done', output: data.toolCall.output, durationMs: data.toolCall.durationMs })
            }
            const lastCall = aiMsg.currentToolCalls[aiMsg.currentToolCalls.length - 1]
            if (lastCall && lastCall.status === 'running' &&
                (data.toolCall.callId ? lastCall.callId === data.toolCall.callId : lastCall.name === data.toolCall.name)) {
              lastCall.output = data.toolCall.output
              lastCall.durationMs = data.toolCall.durationMs
              lastCall.status = 'done'
            }
          }
        } else if (type === 'tool_error') {
          if (aiMsg.unified) {
            aiMsg.agentStatus = '工具执行失败'
            const trace = aiMsg.trace.findLast(item => item.status === 'running' &&
              (data.toolCall?.callId ? item.callId === data.toolCall.callId : item.name === data.toolCall?.name))
            if (trace) Object.assign(trace, { status: 'failed', output: data.toolCall.output, durationMs: data.toolCall.durationMs })
          }
        } else if (type === 'step') {
          if (data.step) {
            allSteps.push(data.step)
            aiMsg.reactSteps = [...allSteps]
          }
          aiMsg.currentThought = ''
          aiMsg.currentToolCalls = []
        } else if (type === 'answer') {
          finalAnswer = data.content || ''
          aiMsg.content = finalAnswer
          if (aiMsg.unified) aiMsg.agentStatus = data.sourceVerification?.requestedExternalSourceMissing
            ? '外部检索未取得可核实结果'
            : data.researchStatus
            ? '研究任务已结束，结果见报告状态'
            : aiMsg.intent === 'GENERAL_CONCEPT' ? '知识解释完成，无需调用工具'
              : data.citationSourceVerified ? '回答完成，引用来源已校验' : '回答完成'
          if (aiMsg.unified) {
            aiMsg.evidence = data.evidence || []
            aiMsg.externalEvidence = data.externalEvidence || []
            aiMsg.sourceVerification = data.sourceVerification || null
            aiMsg.execution = data.execution || null
            aiMsg.executionSummary = buildExecutionSummary(data.execution, aiMsg.evidence)
            aiMsg.citationSourceVerified = data.citationSourceVerified === true
            aiMsg.researchStatus = data.researchStatus || null
            aiMsg.tokenUsage = data.tokenUsage || null
            aiMsg.llmCallCount = data.llmCallCount || 0
          }
          // 最终回答只作为内容展示，不放入步骤列表（避免重复）
        } else if (type === 'done') {
          completed = true
          aiMsg.iterations = allSteps.length
        } else if (type === 'error') {
          if (aiMsg.unified) aiMsg.agentStatus = '执行失败'
          throw new Error(data.content || 'Agent 执行出错')
        }
      } catch (e) {
        if (aiMsg.unified) throw e
        console.error('解析 SSE 事件失败', e, dataLines.join('\n'))
      }
    }
    scrollToBottom()
  }

  if (aiMsg.unified && !completed) throw new Error('连接中断，回答尚未完成。请重试。')

  if (!finalAnswer && allSteps.length > 0) {
    const lastStep = allSteps[allSteps.length - 1]
    finalAnswer = lastStep.thought || ''
    aiMsg.content = finalAnswer
  }
  aiMsg.reactSteps = allSteps
  aiMsg.iterations = allSteps.length
  scrollToBottom()
}

// PSE 多 Agent 协作模式：SSE 流式输出，实时展示 Planner规划/Specialist执行/Evaluator评审
async function sendPse(text, aiMsg, request) {
  aiMsg.pseSteps = []
  aiMsg.pseTasks = []
  aiMsg.pseStatus = 'running'

  const response = await fetch('/chat/pse/stream?message=' + encodeURIComponent(text) + modelParam(), {
    method: 'GET',
    headers: { Accept: 'text/event-stream' },
    signal: request.controller.signal
  })
  if (!response.ok) {
    const errText = await response.text()
    throw new Error('HTTP ' + response.status + ' - ' + errText.substring(0, 200))
  }

  const reader = response.body.getReader()
  const decoder = new TextDecoder()
  let buffer = ''
  let finalAnswer = ''
  let allSteps = []

  while (true) {
    const { done, value } = await reader.read()
    if (done) break

    buffer += decoder.decode(value, { stream: true })
    const events = buffer.split('\n\n')
    buffer = events.pop() || ''

    for (const event of events) {
      const lines = event.split('\n')
      const dataLines = []
      for (const line of lines) {
        if (line.startsWith('data:')) {
          let token = line.slice(5)
          if (token.startsWith(' ')) token = token.slice(1)
          dataLines.push(token)
        }
      }
      if (dataLines.length === 0) continue

      try {
        const data = JSON.parse(dataLines.join('\n'))
        const type = data.type

        if (type === 'step' && data.step) {
          allSteps.push(data.step)
          aiMsg.pseSteps = [...allSteps]
        } else if (type === 'answer') {
          finalAnswer = data.content || ''
          aiMsg.content = finalAnswer
        } else if (type === 'done') {
          aiMsg.pseStatus = 'completed'
        } else if (type === 'error') {
          aiMsg.pseStatus = 'failed'
          aiMsg.error = true
          aiMsg.content = data.content || 'PSE 执行出错'
          throw new Error(data.content || 'PSE 执行出错')
        }
      } catch (e) {
        if (e.message && e.message.includes('PSE')) throw e
        console.error('解析 SSE 事件失败', e, dataLines.join('\n'))
      }
    }
    scrollToBottom()
  }

  if (!finalAnswer && allSteps.length > 0) {
    const lastStep = allSteps[allSteps.length - 1]
    finalAnswer = lastStep.content || lastStep.title || ''
    aiMsg.content = finalAnswer
  }
  aiMsg.pseSteps = allSteps
  aiMsg.pseStatus = aiMsg.pseStatus || 'completed'
  scrollToBottom()
}

// 普通对话模式：SSE 流式输出
async function sendStream(text, aiMsg, request) {
  const response = await fetch('/chat/stream?message=' + encodeURIComponent(text) + modelParam() + historyParam(), {
    method: 'GET',
    headers: { Accept: 'text/event-stream' },
    signal: request.controller.signal
  })
  if (!response.ok) {
    const errText = await response.text()
    throw new Error('HTTP ' + response.status + ' - ' + errText.substring(0, 200))
  }

  const reader = response.body.getReader()
  const decoder = new TextDecoder()
  let buffer = ''

  while (true) {
    const { done, value } = await reader.read()
    if (done) break

    buffer += decoder.decode(value, { stream: true })

    // SSE 事件以 \n\n 分隔，每个事件内可能有多个 data: 行
    // 正确解析：按 \n\n 分割事件，收集每个事件的所有 data: 行
    const events = buffer.split('\n\n')
    buffer = events.pop() || '' // 最后一个事件可能不完整，保留到 buffer

    for (const event of events) {
      // SSE 规范：每个事件内可能有多个 data: 行，多个 data 行的值用 \n 连接
      const lines = event.split('\n')
      const dataLines = []
      for (const line of lines) {
        if (line.startsWith('data:')) {
          let token = line.slice(5)
          // 去掉行首的一个空格（SSE 规范：data: 后面有一个空格）
          if (token.startsWith(' ')) token = token.slice(1)
          dataLines.push(token)
        }
      }
      if (dataLines.length > 0) {
        let eventData = dataLines.join('\n')
        // 处理 JSON 字符串转义
        if (eventData.startsWith('"') && eventData.endsWith('"')) {
          eventData = eventData.slice(1, -1)
        }
        eventData = eventData.replace(/\\n/g, '\n').replace(/\\"/g, '"').replace(/\\\\/g, '\\')
        aiMsg.content += eventData
        scrollToBottom()
      }
    }
  }
}
</script>

<style scoped>
.app { display: flex; flex-direction: row; height: 100vh; overflow: hidden; }

/* 左侧会话列表 */
.sidebar {
  width: 260px;
  flex-shrink: 0;
  height: 100%;
  overflow: hidden;
}

/* 主内容区 */
.main-content-wrapper {
  flex: 1;
  display: flex;
  flex-direction: column;
  height: 100%;
  overflow: hidden;
}

header {
  background: #fff; border-bottom: 1px solid #e4e7ed; padding: 16px 24px;
  display: flex; align-items: center; gap: 12px;
}
.logo {
  width: 36px; height: 36px; background: linear-gradient(135deg, #6b8cff, #4a6cf7);
  border-radius: 8px; display: flex; align-items: center; justify-content: center;
  color: #fff; font-weight: 700; font-size: 14px;
}
header h1 { font-size: 16px; color: #1f2937; }
.model { font-size: 12px; color: #9ca3af; }
.header-actions {
  margin-left: auto;
  display: flex;
  gap: 8px;
}
.header-btn {
  font-size: 12px;
  padding: 5px 12px;
  border: 1px solid #e5e7eb;
  border-radius: 6px;
  background: #fff;
  color: #4b5563;
  cursor: pointer;
  transition: all 0.2s;
}
.header-btn:hover {
  background: #f3f4f6;
  border-color: #d1d5db;
  color: #1f2937;
}
.header-btn.danger {
  color: #ef4444;
  border-color: #fecaca;
}
.header-btn.danger:hover {
  background: #fef2f2;
  border-color: #fca5a5;
}

/* 模式切换 */
.mode-switch {
  background: #f8f9fb;
  border-bottom: 1px solid #e4e7ed;
  padding: 10px 24px;
  display: flex;
  flex-direction: column;
  gap: 8px;
  max-width: 1200px;
  width: 100%;
  margin: 0 auto;
}
.mode-row {
  display: flex;
  align-items: center;
  gap: 12px;
}
.mode-buttons {
  display: flex;
  gap: 8px;
  flex-wrap: wrap;
}
.advanced-modes { position: relative; align-self: center; font-size: 13px; color: #475569; }
.advanced-modes summary { cursor: pointer; padding: 6px 10px; }
.advanced-modes[open] { display: flex; flex-wrap: wrap; gap: 6px; }
.selection-hint { padding: 5px 24px; background: #f8f9fb; color: #475569; font-size: 12px; }
.mode-switch button {
  background: #fff;
  color: #6b7280;
  border: 1px solid #d1d5db;
  border-radius: 8px;
  padding: 6px 14px;
  font-size: 13px;
  font-weight: 500;
  cursor: pointer;
  transition: all 0.2s;
  white-space: nowrap;
}
.mode-switch button:hover { border-color: #4a6cf7; color: #4a6cf7; }
.mode-switch button.active { background: #4a6cf7; color: #fff; border-color: #4a6cf7; }
.mode-hint {
  font-size: 12px;
  color: #9ca3af;
  padding-left: 2px;
}
.model-select-wrap {
  margin-left: auto;
  display: flex;
  align-items: center;
  gap: 4px;
  flex-shrink: 0;
}
.model-select {
  padding: 6px 10px;
  font-size: 12px;
  border: 1px solid #d1d5db;
  border-radius: 8px;
  background: #fff;
  color: #1f2937;
  cursor: pointer;
  outline: none;
  max-width: 240px;
}
.model-select:focus { border-color: #4a6cf7; }
.model-manage-btn {
  font-size: 13px;
  width: 28px;
  height: 28px;
  border: 1px solid #d1d5db;
  border-radius: 8px;
  background: #fff;
  cursor: pointer;
  display: flex;
  align-items: center;
  justify-content: center;
  transition: all 0.15s;
}
.model-manage-btn:hover { border-color: #4a6cf7; background: #f5f7ff; }

/* ---- 内容区水平布局：主内容 + 右侧 Runtime 面板 ---- */
.content-wrapper {
  display: flex;
  flex-direction: row;
  flex-wrap: nowrap;
  flex: 1;
  min-height: 0;
  overflow: hidden;
}
.main-content {
  flex: 1;
  display: flex;
  flex-direction: column;
  min-width: 0;
  overflow: hidden;
}
@media (max-width: 720px) {
  .sidebar { width: min(78vw, 260px); position: absolute; z-index: 20; box-shadow: 8px 0 24px #0002; }
  header { padding: 10px 12px; }
  header .model { display: none; }
  .main-content-wrapper { min-width: 0; }
}

</style>

<!-- ============================================================
     滚动条策略 B（全局，非 scoped）：hover 才显示
     所有可滚动容器默认隐藏滚动条（轨道常驻透明、不占布局抖动），
     鼠标悬停到该容器时显示灰色细滚动条。
     主聊天区 / 长时面板 / 会话 / 右侧面板 / 步骤日志 / 代码块 统一。
     ============================================================ -->
<style>
.chat-container,
.sessions,
.runtime-panel,
.longtask-panel,
.longtask-panel .step-list,
.longtask-panel .log-list,
.longtask-panel .task-message-input,
.code-block-wrapper pre {
  scrollbar-width: thin;
  scrollbar-color: transparent transparent;
  -ms-overflow-style: none;
}
.chat-container::-webkit-scrollbar,
.sessions::-webkit-scrollbar,
.runtime-panel::-webkit-scrollbar,
.longtask-panel::-webkit-scrollbar,
.longtask-panel .step-list::-webkit-scrollbar,
.longtask-panel .log-list::-webkit-scrollbar,
.longtask-panel .task-message-input::-webkit-scrollbar,
.code-block-wrapper pre::-webkit-scrollbar {
  width: 6px;
  height: 6px;
}
.chat-container::-webkit-scrollbar-thumb,
.sessions::-webkit-scrollbar-thumb,
.runtime-panel::-webkit-scrollbar-thumb,
.longtask-panel::-webkit-scrollbar-thumb,
.longtask-panel .step-list::-webkit-scrollbar-thumb,
.longtask-panel .log-list::-webkit-scrollbar-thumb,
.longtask-panel .task-message-input::-webkit-scrollbar-thumb,
.code-block-wrapper pre::-webkit-scrollbar-thumb {
  background: transparent;
  border-radius: 3px;
}
.chat-container:hover,
.chat-container:active,
.sessions:hover,
.sessions:active,
.runtime-panel:hover,
.runtime-panel:active,
.longtask-panel:hover,
.longtask-panel:active,
.longtask-panel .step-list:hover,
.longtask-panel .step-list:active,
.longtask-panel .log-list:hover,
.longtask-panel .log-list:active,
.longtask-panel .task-message-input:hover,
.longtask-panel .task-message-input:active,
.code-block-wrapper pre:hover,
.code-block-wrapper pre:active {
  scrollbar-color: #d1d5db transparent;
}
.chat-container:hover::-webkit-scrollbar-thumb,
.chat-container:active::-webkit-scrollbar-thumb,
.sessions:hover::-webkit-scrollbar-thumb,
.sessions:active::-webkit-scrollbar-thumb,
.runtime-panel:hover::-webkit-scrollbar-thumb,
.runtime-panel:active::-webkit-scrollbar-thumb,
.longtask-panel:hover::-webkit-scrollbar-thumb,
.longtask-panel:active::-webkit-scrollbar-thumb,
.longtask-panel .step-list:hover::-webkit-scrollbar-thumb,
.longtask-panel .step-list:active::-webkit-scrollbar-thumb,
.longtask-panel .log-list:hover::-webkit-scrollbar-thumb,
.longtask-panel .log-list:active::-webkit-scrollbar-thumb,
.longtask-panel .task-message-input:hover::-webkit-scrollbar-thumb,
.longtask-panel .task-message-input:active::-webkit-scrollbar-thumb,
.code-block-wrapper pre:hover::-webkit-scrollbar-thumb,
.code-block-wrapper pre:active::-webkit-scrollbar-thumb {
  background: #d1d5db;
}

/* ============================================================
   代码块包装器样式（全局，enhanceCodeBlocks 生成）
   ============================================================ */
.code-block-wrapper {
  position: relative;
  margin: 10px 0;
  border-radius: 8px;
  overflow: hidden;
  background: #1e293b;
  border: 1px solid #334155;
}
.code-block-wrapper pre {
  margin: 0 !important;
  padding: 14px 16px !important;
  background: transparent !important;
  border-radius: 0 !important;
  overflow-x: auto;
  font-size: 13px;
  line-height: 1.6;
  color: #e2e8f0;
  font-family: 'SF Mono', 'Fira Code', Monaco, 'Cascadia Code', monospace;
}
.code-block-wrapper pre code {
  background: transparent !important;
  padding: 0 !important;
  color: inherit !important;
  font-family: inherit !important;
  font-size: inherit !important;
}
.code-block-header {
  display: flex;
  align-items: center;
  justify-content: space-between;
  padding: 6px 14px;
  background: #0f172a;
  border-bottom: 1px solid #334155;
  min-height: 32px;
}
.code-block-lang {
  font-size: 11px;
  font-weight: 600;
  color: #94a3b8;
  text-transform: uppercase;
  letter-spacing: 0.5px;
  font-family: 'SF Mono', Monaco, monospace;
}
.code-copy-btn {
  display: inline-flex;
  align-items: center;
  gap: 4px;
  padding: 3px 10px;
  font-size: 11px;
  font-weight: 500;
  color: #94a3b8;
  background: transparent;
  border: 1px solid #475569;
  border-radius: 4px;
  cursor: pointer;
  transition: all 0.15s ease;
  font-family: -apple-system, BlinkMacSystemFont, 'Segoe UI', sans-serif;
}
.code-copy-btn:hover {
  color: #e2e8f0;
  background: #334155;
  border-color: #64748b;
}
.code-copy-btn.copied {
  color: #4ade80;
  border-color: #22c55e;
  background: rgba(34, 197, 94, 0.1);
}
.code-copy-btn:active {
  transform: scale(0.97);
}

/* 隐私管理浮层 */
.modal-overlay {
  position: fixed;
  top: 0;
  left: 0;
  right: 0;
  bottom: 0;
  background: rgba(0, 0, 0, 0.5);
  display: flex;
  align-items: center;
  justify-content: center;
  z-index: 1000;
}

.modal-content.privacy-modal {
  background: white;
  border-radius: 12px;
  width: 90%;
  max-width: 600px;
  max-height: 85vh;
  overflow-y: auto;
  box-shadow: 0 20px 25px -5px rgba(0, 0, 0, 0.1), 0 10px 10px -5px rgba(0, 0, 0, 0.04);
}

.modal-header {
  display: flex;
  align-items: center;
  justify-content: space-between;
  padding: 16px 20px;
  border-bottom: 1px solid #e5e7eb;
  position: sticky;
  top: 0;
  background: white;
  z-index: 1;
}

.modal-header h3 {
  margin: 0;
  font-size: 16px;
  color: #1a1b1c;
}

.modal-close {
  background: none;
  border: none;
  font-size: 24px;
  cursor: pointer;
  color: #6b7280;
  padding: 0 4px;
  line-height: 1;
}

.modal-close:hover {
  color: #1a1b1c;
}
</style>
