<template>
  <div class="rag-panel">
    <div class="rag-upload">
      <label class="upload-btn" :class="{ disabled: uploading }">
        <input type="file" @change="handleFileSelect" :accept="selectionMode ? '.pdf' : '.txt,.md,.pdf,.json,.xml,.java,.py,.js,.ts'" hidden />
        {{ uploading ? '上传中...' : (selectionMode ? '📎 上传 PDF' : '📎 上传文档') }}
      </label>
      <span class="rag-stats">
        {{ visibleDocuments.length }} 个文档 · {{ totalChunks }} 个向量块
      </span>
      <button v-if="selectionMode" type="button" @click="emit('scope-change', 'ALL')">全部论文</button>
      <button v-if="selectionMode" type="button" @click="emit('scope-change', 'NONE')">本轮不使用论文</button>
    </div>
    <div v-if="uploading" role="status">{{ uploadStatus }}</div>
    <div v-if="uploadError" role="alert">{{ uploadError }}</div>
    <div v-if="selectionMode && scopeMode === 'NONE'" role="status">已明确选择本轮不使用论文；新上传论文不会加入当前检索范围。</div>
    <details :open="!selectionMode" class="paper-resource-list">
      <summary>论文资源 · {{ scopeMode === 'NONE' ? '本轮不使用论文' : scopeMode === 'AUTO' ? `自动使用可用论文（${resources.filter(item => item.retrievable).length} 篇）` : scopeMode === 'ALL' ? `全部可用论文（${resources.filter(item => item.retrievable).length} 篇）` : `指定论文（已选 ${selectedIds.length} 篇）` }}</summary>
    <div v-if="visibleDocuments.length" class="rag-doc-list">
      <div v-for="doc in visibleDocuments" :key="doc.docId" class="rag-doc-item">
        <label v-if="selectionMode && doc.fileName?.toLowerCase().endsWith('.pdf')" class="paper-choice">
          <input type="checkbox" :disabled="!resourceFor(doc.docId)?.retrievable" :checked="selectedIds.includes(doc.docId)" @change="togglePaper(doc.docId)" /> 参与分析
        </label>
        <span class="doc-name">{{ doc.fileName }}</span>
        <span v-if="selectionMode" class="doc-meta">{{ resourceFor(doc.docId)?.reason || '正在确认资源状态' }}</span>
        <span class="doc-meta">{{ doc.chunkCount }} 块 · {{ formatSize(doc.size) }} · {{ doc.uploadTime }}</span>
        <div class="doc-actions">
          <button class="doc-preview" @click="previewDocument(doc)">预览</button>
          <button class="doc-delete" @click="deleteDocument(doc.docId)">删除</button>
        </div>
      </div>
    </div>
    <div v-else class="rag-empty">暂无论文，可上传 PDF 后提问</div>
    </details>

    <!-- 文档预览浮层 -->
    <div v-if="previewDoc" class="preview-overlay" @click.self="closePreview">
      <div class="preview-panel">
        <div class="preview-header">
          <span class="preview-title">📄 {{ previewDoc.fileName }}</span>
          <span class="preview-meta">{{ previewDoc.chunkCount }} 个向量块 · {{ formatSize(previewDoc.size) }}</span>
          <button class="preview-close" @click="closePreview">✕</button>
        </div>
        <div v-if="previewLoading" class="preview-loading">加载中...</div>
        <div v-else-if="previewError" class="preview-error">{{ previewError }}</div>
        <div v-else class="preview-content" v-html="renderedContent"></div>
      </div>
    </div>
  </div>
</template>

<script setup>
import { ref, computed, onMounted } from 'vue'
import { renderMarkdown } from '../utils/markdown'
import { createLatestResourceGate } from '../utils/paperScope'

const props = defineProps({
  selectionMode: { type: Boolean, default: false },
  selectedIds: { type: Array, default: () => [] },
  scopeMode: { type: String, default: 'AUTO' },
  sessionId: { type: String, default: '' }
})
const emit = defineEmits(['selection-change', 'scope-change', 'upload-complete'])

function togglePaper(docId) {
  const ids = props.selectedIds.includes(docId)
    ? props.selectedIds.filter(id => id !== docId)
    : [...props.selectedIds, docId]
  emit('selection-change', { sessionId: props.sessionId, ids,
    expectedIds: [...props.selectedIds] })
}

// RAG 文档管理
const documents = ref([])
const resources = ref([])
const resourceGate = createLatestResourceGate()
const resourceFor = docId => resources.value.find(item => item.docId === docId)
const uploading = ref(false)
const uploadStatus = ref('')
const uploadError = ref('')
const visibleDocuments = computed(() => props.selectionMode
  ? documents.value.filter(doc => doc.fileName?.toLowerCase().endsWith('.pdf'))
  : documents.value)

// 文档预览
const previewDoc = ref(null)
const previewContent = ref('')
const previewLoading = ref(false)
const previewError = ref('')

const totalChunks = computed(() => visibleDocuments.value.reduce((sum, d) => sum + d.chunkCount, 0))

const renderedContent = computed(() => {
  if (!previewContent.value) return ''
  try {
    return renderMarkdown(previewContent.value)
  } catch {
    const escaped = previewContent.value.replaceAll('&', '&amp;').replaceAll('<', '&lt;')
      .replaceAll('>', '&gt;').replaceAll('"', '&quot;').replaceAll("'", '&#39;')
    return `<pre>${escaped}</pre>`
  }
})

function formatSize(bytes) {
  if (bytes < 1024) return bytes + ' B'
  if (bytes < 1024 * 1024) return (bytes / 1024).toFixed(1) + ' KB'
  return (bytes / (1024 * 1024)).toFixed(1) + ' MB'
}

async function loadDocuments() {
  const generation = resourceGate.begin()
  try {
    const [res, status] = await Promise.all([fetch('/rag/documents'),
      props.selectionMode ? fetch('/rag/papers/resources') : Promise.resolve(null)])
    if (res.ok && (!status || status.ok)) {
      const nextDocuments = await res.json()
      const nextResources = status ? await status.json() : []
      if (resourceGate.isCurrent(generation)) {
        documents.value = nextDocuments
        resources.value = nextResources
        uploadError.value = ''
      }
      return nextResources
    } else {
      if (resourceGate.isCurrent(generation))
        uploadError.value = `加载论文资源失败：HTTP ${res.ok ? status?.status : res.status}`
    }
  } catch (e) {
    if (resourceGate.isCurrent(generation)) uploadError.value = '加载论文列表失败：' + e.message
  }
  return []
}

async function handleFileSelect(event) {
  const file = event.target.files[0]
  if (!file || uploading.value) return
  await uploadDocument(file)
  event.target.value = ''
}

async function uploadDocument(file) {
  const uploadSessionId = props.sessionId
  uploading.value = true
  uploadError.value = ''
  uploadStatus.value = `${file.name} · 上传 0%`
  try {
    const formData = new FormData()
    formData.append('file', file)
    const uploaded = await new Promise((resolve, reject) => {
      const xhr = new XMLHttpRequest()
      xhr.open('POST', '/rag/documents')
      xhr.upload.onprogress = event => {
        if (event.lengthComputable) uploadStatus.value = `${file.name} · 上传 ${Math.round(event.loaded / event.total * 100)}%`
      }
      xhr.upload.onload = () => { uploadStatus.value = `${file.name} · 正在解析并建立索引` }
      xhr.onload = () => xhr.status >= 200 && xhr.status < 300
        ? resolve(JSON.parse(xhr.responseText)) : reject(new Error(`HTTP ${xhr.status}: ${xhr.responseText.slice(0, 160)}`))
      xhr.onerror = () => reject(new Error('网络连接中断'))
      xhr.send(formData)
    })
    const refreshedResources = await loadDocuments()
    if (props.selectionMode) emit('upload-complete', {
      sessionId: uploadSessionId, docId: uploaded.docId,
      retrievable: refreshedResources.some(item => item.docId === uploaded.docId && item.retrievable)
    })
  } catch (e) {
    uploadError.value = '上传或解析失败：' + e.message
  } finally {
    uploading.value = false
    uploadStatus.value = ''
  }
}

async function deleteDocument(docId) {
  if (!confirm('确定删除该文档？')) return
  try {
    const res = await fetch('/rag/documents/' + docId, { method: 'DELETE' })
    if (res.ok) {
      await loadDocuments()
    } else {
      uploadError.value = `删除失败：HTTP ${res.status}`
    }
  } catch (e) {
    uploadError.value = '删除失败：' + e.message
  }
}

async function previewDocument(doc) {
  previewDoc.value = doc
  previewContent.value = ''
  previewLoading.value = true
  previewError.value = ''
  try {
    const res = await fetch('/rag/documents/' + doc.docId + '/content')
    if (res.ok) {
      const data = await res.json()
      previewContent.value = data.content || '（文档内容为空）'
    } else if (res.status === 404) {
      previewError.value = '该文档上传于预览功能上线前，暂无内容缓存。请重新上传文档以启用预览。'
    } else {
      previewError.value = '加载失败：' + res.status
    }
  } catch (e) {
    previewError.value = '加载失败：' + e.message
  } finally {
    previewLoading.value = false
  }
}

function closePreview() {
  previewDoc.value = null
  previewContent.value = ''
  previewError.value = ''
}

onMounted(() => {
  loadDocuments()
})
</script>

<style scoped>
.rag-panel {
  padding: 12px 24px;
  background: #f8f9fb;
  border-bottom: 1px solid #e8eaed;
}
.paper-choice { white-space: nowrap; font-size: 12px; }
.rag-upload {
  display: flex;
  align-items: center;
  gap: 12px;
  margin-bottom: 8px;
}
.upload-btn {
  display: inline-block;
  padding: 6px 14px;
  background: #4a6cf7;
  color: #fff;
  border-radius: 6px;
  font-size: 13px;
  cursor: pointer;
  transition: background 0.15s;
}
.upload-btn:hover {
  background: #3b5de7;
}
.upload-btn.disabled {
  opacity: 0.6;
  cursor: not-allowed;
}
.rag-stats {
  font-size: 12px;
  color: #6b7280;
}
.rag-doc-list {
  display: flex;
  flex-direction: column;
  gap: 4px;
}
.rag-doc-item {
  display: flex;
  align-items: center;
  gap: 12px;
  padding: 6px 10px;
  background: #fff;
  border-radius: 6px;
  border: 1px solid #eef0f3;
}
.doc-name {
  font-size: 13px;
  font-weight: 500;
  color: #1f2937;
  flex: 1;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}
.doc-meta {
  font-size: 11px;
  color: #9ca3af;
  flex-shrink: 0;
}
.doc-actions {
  display: flex;
  gap: 6px;
  flex-shrink: 0;
}
.doc-preview {
  padding: 3px 10px;
  font-size: 11px;
  color: #3b82f6;
  background: #eff6ff;
  border: 1px solid #bfdbfe;
  border-radius: 4px;
  cursor: pointer;
  transition: all 0.15s;
}
.doc-preview:hover {
  background: #dbeafe;
}
.doc-delete {
  padding: 3px 10px;
  font-size: 11px;
  color: #ef4444;
  background: #fef2f2;
  border: 1px solid #fecaca;
  border-radius: 4px;
  cursor: pointer;
  transition: all 0.15s;
}
.doc-delete:hover {
  background: #fee2e2;
}
.rag-empty {
  font-size: 12px;
  color: #9ca3af;
  text-align: center;
  padding: 4px;
}

/* 文档预览浮层 */
.preview-overlay {
  position: fixed;
  inset: 0;
  background: rgba(0, 0, 0, 0.5);
  backdrop-filter: blur(2px);
  z-index: 1000;
  display: flex;
  align-items: center;
  justify-content: center;
}
.preview-panel {
  width: 720px;
  max-width: 90vw;
  max-height: 80vh;
  background: #fff;
  border-radius: 12px;
  box-shadow: 0 20px 60px rgba(0, 0, 0, 0.3);
  display: flex;
  flex-direction: column;
  overflow: hidden;
}
.preview-header {
  display: flex;
  align-items: center;
  gap: 12px;
  padding: 14px 18px;
  border-bottom: 1px solid #e5e7eb;
  background: #f9fafb;
}
.preview-title {
  font-size: 14px;
  font-weight: 600;
  color: #1f2937;
  flex: 1;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}
.preview-meta {
  font-size: 11px;
  color: #9ca3af;
  flex-shrink: 0;
}
.preview-close {
  width: 28px;
  height: 28px;
  border: none;
  border-radius: 6px;
  background: transparent;
  color: #9ca3af;
  font-size: 14px;
  cursor: pointer;
  display: flex;
  align-items: center;
  justify-content: center;
  flex-shrink: 0;
}
.preview-close:hover {
  background: #f3f4f6;
  color: #374151;
}
.preview-loading,
.preview-error {
  padding: 40px 20px;
  text-align: center;
  font-size: 13px;
  color: #6b7280;
}
.preview-error {
  color: #ef4444;
}
.preview-content {
  flex: 1;
  overflow-y: auto;
  padding: 18px 22px;
  font-size: 13px;
  line-height: 1.7;
  color: #374151;
}
.preview-content :deep(h1),
.preview-content :deep(h2),
.preview-content :deep(h3) {
  margin: 16px 0 8px;
  color: #1f2937;
}
.preview-content :deep(p) {
  margin: 8px 0;
}
.preview-content :deep(code) {
  background: #f3f4f6;
  padding: 1px 5px;
  border-radius: 3px;
  font-size: 12px;
  font-family: 'SF Mono', Monaco, monospace;
}
.preview-content :deep(pre) {
  background: #1f2937;
  color: #e5e7eb;
  padding: 12px 14px;
  border-radius: 6px;
  overflow-x: auto;
  margin: 10px 0;
}
.preview-content :deep(pre code) {
  background: none;
  padding: 0;
  color: inherit;
}
.preview-content :deep(blockquote) {
  border-left: 3px solid #d1d5db;
  padding-left: 12px;
  color: #6b7280;
  margin: 10px 0;
}
.preview-content :deep(table) {
  border-collapse: collapse;
  width: 100%;
  margin: 10px 0;
}
.preview-content :deep(th),
.preview-content :deep(td) {
  border: 1px solid #e5e7eb;
  padding: 6px 10px;
  text-align: left;
  font-size: 12px;
}
.preview-content :deep(th) {
  background: #f9fafb;
  font-weight: 600;
}
.preview-content :deep(hr) {
  border: none;
  border-top: 1px solid #e5e7eb;
  margin: 16px 0;
}
</style>
