import test from 'node:test'
import assert from 'node:assert/strict'
import { buildExecutionSummary } from '../src/utils/executionSummary.js'
import { toolTotals, formatToolTotals, formatMetric, formatExecutionSummary } from '../src/utils/messageStats.js'

const execution = {
  tools: {
    search_papers: { requested: 4, succeeded: 4, failed: 0 },
    arxiv_search_papers: { requested: 1, succeeded: 1, failed: 0 }
  },
  vectorQueries: 8,
  rerankCalls: 4,
  localEvidenceFragments: 10,
  diagnostics: { mcpDiscovery: { status: 'discovered' } }
}
const evidence = [{ chunkId: 'a' }, { chunkId: 'b' }]
const expected = {
  toolRequested: 5,
  toolSucceeded: 5,
  toolFailed: 0,
  evidenceCount: 2,
  localEvidenceFragments: 10,
  vectorQueries: 8,
  rerankCalls: 4,
  mcpCalls: 1
}

test('builds a lightweight summary from the real execution shape', () => {
  assert.deepEqual(buildExecutionSummary(execution, evidence), expected)
})

test('MCP calls are zero when MCP is disabled and unknown without diagnostics', () => {
  const disabled = buildExecutionSummary({
    tools: { search_papers: { requested: 2, succeeded: 1, failed: 1 } },
    vectorQueries: 3,
    rerankCalls: 2,
    diagnostics: { mcpDiscovery: { status: 'disabled' } }
  }, [])
  assert.equal(disabled.mcpCalls, 0)
  assert.equal(disabled.toolRequested, 2)
  assert.equal(disabled.toolSucceeded, 1)
  assert.equal(disabled.toolFailed, 1)

  const unknown = buildExecutionSummary({
    tools: { search_papers: { requested: 1, succeeded: 1, failed: 0 } },
    vectorQueries: 1,
    rerankCalls: 0
  }, [])
  assert.equal(unknown.mcpCalls, null)
})

test('missing execution produces no summary', () => {
  assert.equal(buildExecutionSummary(null, []), null)
  assert.equal(buildExecutionSummary({}, []), null)
})

test('tool totals prefer the persisted summary, then live execution, then trace', () => {
  assert.deepEqual(toolTotals({ executionSummary: expected }),
    { requested: 5, succeeded: 5, failed: 0, interrupted: 0, known: true })
  assert.deepEqual(toolTotals({ execution }),
    { requested: 5, succeeded: 5, failed: 0, interrupted: 0, known: true })
  assert.deepEqual(toolTotals({ trace: [{ status: 'done' }, { status: 'failed' }, { status: 'running' }] }),
    { requested: 3, succeeded: 1, failed: 1, interrupted: 1, known: true })
})

test('old messages without any statistics are unknown, not zero', () => {
  const totals = toolTotals({})
  assert.equal(totals.known, false)
  assert.equal(totals.interrupted, null)
  assert.equal(formatToolTotals(totals), '工具统计：历史数据未记录')
  assert.equal(formatMetric(null), '未记录')
  assert.equal(formatMetric(0), '0')
})

test('verified citations and local fragments are separate metrics', () => {
  const summary = buildExecutionSummary({ ...execution, localEvidenceFragments: 10 }, [])
  assert.equal(summary.evidenceCount, 0)
  assert.equal(summary.localEvidenceFragments, 10)
  assert.match(formatExecutionSummary(summary), /本地检索片段 10 条 · 已核实引用 0 条/)
})

test('equal fragment and citation counts are displayed independently', () => {
  const summary = buildExecutionSummary({ ...execution, localEvidenceFragments: 2 }, evidence)
  assert.match(formatExecutionSummary(summary), /本地检索片段 2 条 · 已核实引用 2 条/)
})

test('old summaries without fragment counts show unrecorded, never a derived value', () => {
  const summary = { ...expected, localEvidenceFragments: undefined }
  assert.match(formatExecutionSummary(summary), /本地检索片段 未记录 条/)
  assert.equal(formatExecutionSummary(null), '')
})

test('executionSummary survives localStorage save and restore', async () => {
  const data = new Map()
  globalThis.window = {}
  globalThis.localStorage = {
    getItem: key => data.get(key) ?? null,
    setItem: (key, value) => data.set(key, value)
  }
  const { nextTick } = await import('vue')
  const { useSessions } = await import('../src/composables/useSessions.js')
  const storageKey = 'spring-harness-sessions-execution-summary-test'

  const store = useSessions('execution-summary-test')
  store.currentMessages.value.push({
    id: 'message-1', role: 'ai', content: 'ok', executionSummary: expected
  })
  await nextTick()

  const saved = JSON.parse(data.get(storageKey))
  assert.deepEqual(saved[0].messages[0].executionSummary, expected)
  assert.equal(saved[0].messages[0].id, 'message-1')

  const restored = useSessions('execution-summary-test')
  assert.deepEqual(restored.currentMessages.value[0].executionSummary, expected)
  assert.equal(restored.currentMessages.value[0].id, 'message-1')
})
