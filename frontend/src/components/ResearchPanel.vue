<template>
  <section class="research-panel">
    <h2>文献分析（兼容入口）</h2>
    <p>不选择时分析全部已上传 PDF；也可指定任意数量的论文。</p>
    <div class="paper-selects">
      <label v-for="doc in pdfs" :key="doc.docId"><input v-model="selectedIds" type="checkbox" :value="doc.docId" /> {{ doc.fileName }}</label>
      <button type="button" @click="selectedIds = []">全部论文</button>
      <button type="button" @click="loadPapers">刷新列表</button>
    </div>
    <label class="question-label">研究问题
      <textarea v-model="question" rows="3" maxlength="1000" placeholder="例如：分析这些论文的方法和实验结果" />
    </label>
    <button type="button" :disabled="loading || !ready" @click="analyze">
      {{ loading ? '分析中...' : '开始分析' }}
    </button>
    <p v-if="error" role="alert">{{ error }}</p>
    <template v-if="result">
      <p>{{ result.citationSourceVerified ? '引用来源已通过文档、页码和 chunkId 校验；结论内容尚未经语义验证' : '未取得足够的可核验引用' }} ·
        实际检索 {{ result.executedToolCalls?.length || 0 }} 次 · 模型调用 {{ result.llmCallCount || 0 }} 次</p>
      <article class="report" v-html="renderMarkdown(result.markdown)" />
      <h3>来源证据</h3>
      <ul v-if="result.evidence?.length">
        <li v-for="item in result.evidence" :key="item.chunkId">
          <strong>{{ item.paperName }}</strong> · 第 {{ item.pageNumber }} 页 ·
          <code>{{ item.docId }} / {{ item.chunkId }}</code>
          <p>{{ item.content }}</p>
        </li>
      </ul>
      <p v-else>未找到充分证据。</p>
    </template>
  </section>
</template>

<script setup>
import { computed, onMounted, ref } from 'vue'
import { renderMarkdown } from '../utils/markdown'

const pdfs = ref([])
const selectedIds = ref([])
const question = ref('')
const loading = ref(false)
const error = ref('')
const result = ref(null)
const ready = computed(() => question.value.trim())

async function loadPapers() {
  error.value = ''
  try {
    const response = await fetch('/rag/documents')
    if (!response.ok) throw new Error(`文档列表请求失败：${response.status}`)
    pdfs.value = (await response.json()).filter(doc => doc.fileName?.toLowerCase().endsWith('.pdf'))
    selectedIds.value = selectedIds.value.filter(id => pdfs.value.some(doc => doc.docId === id))
  } catch (e) {
    error.value = e.message
  }
}

async function analyze() {
  if (!ready.value || loading.value) return
  loading.value = true
  error.value = ''
  result.value = null
  try {
    const response = await fetch('/api/research/analyze', {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ question: question.value.trim(), docIds: [...selectedIds.value], model: 'qwen-plus' })
    })
    const data = await response.json()
    if (!response.ok) throw new Error(data.error || `分析失败：${response.status}`)
    result.value = data
  } catch (e) {
    error.value = e.message
  } finally {
    loading.value = false
  }
}

onMounted(loadPapers)
</script>

<style scoped>
.research-panel { padding: 20px; overflow: auto; width: 100%; }
.research-panel h2 { margin-top: 0; }
.paper-selects { display: flex; gap: 12px; flex-wrap: wrap; margin: 16px 0; }
.paper-selects label { display: flex; flex-direction: column; gap: 5px; min-width: 220px; }
.paper-selects select, .question-label textarea { padding: 8px; border: 1px solid #cbd5e1; border-radius: 6px; }
.question-label { display: flex; flex-direction: column; gap: 5px; margin-bottom: 12px; }
.report { margin-top: 20px; line-height: 1.65; }
.research-panel li { margin-bottom: 16px; overflow-wrap: anywhere; }
.research-panel li p { white-space: pre-wrap; }
</style>
