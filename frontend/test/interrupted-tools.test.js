import test from 'node:test'
import assert from 'node:assert/strict'
import { toolTotals, formatToolTotals, markInterruptedToolCalls } from '../src/utils/messageStats.js'

test('stopping while a tool is running marks it unfinished, not failed', () => {
  const trace = [{ name: 'search_papers', status: 'running' }]
  markInterruptedToolCalls(trace)
  assert.equal(trace[0].status, 'interrupted')

  const totals = toolTotals({ trace })
  assert.deepEqual(totals, { requested: 1, succeeded: 0, failed: 0, interrupted: 1, known: true })
  assert.match(formatToolTotals(totals), /未完成 1/)
  assert.doesNotMatch(formatToolTotals(totals), /失败 1/)
})

test('a completed tool stays successful when a later step is stopped', () => {
  const trace = [{ name: 'search_papers', status: 'done' }, { name: 'arxiv_search_papers', status: 'running' }]
  markInterruptedToolCalls(trace)
  assert.deepEqual(trace.map(item => item.status), ['done', 'interrupted'])
  assert.deepEqual(toolTotals({ trace }),
    { requested: 2, succeeded: 1, failed: 0, interrupted: 1, known: true })
})

test('a failed tool remains failed and produces no unfinished count', () => {
  const trace = [{ name: 'search_papers', status: 'failed' }]
  const totals = toolTotals({ trace })
  assert.deepEqual(totals, { requested: 1, succeeded: 0, failed: 1, interrupted: 0, known: true })
  assert.doesNotMatch(formatToolTotals(totals), /未完成/)
})

test('old history with a persisted running status is shown as unfinished', () => {
  const totals = toolTotals({ trace: [{ name: 'search_papers', status: 'running' }] })
  assert.deepEqual(totals, { requested: 1, succeeded: 0, failed: 0, interrupted: 1, known: true })
})

test('old history without trace or summary stays unknown', () => {
  const totals = toolTotals({ role: 'ai', content: 'old answer' })
  assert.equal(totals.known, false)
  assert.equal(formatToolTotals(totals), '工具统计：历史数据未记录')
})

test('mixed done, failed and unfinished calls are counted separately', () => {
  const totals = toolTotals({
    trace: [{ status: 'done' }, { status: 'failed' }, { status: 'running' }, { status: 'interrupted' }]
  })
  assert.deepEqual(totals,
    { requested: 4, succeeded: 1, failed: 1, interrupted: 2, known: true })
})

test('interrupted trace survives localStorage save and restore', async () => {
  const data = new Map()
  globalThis.window = {}
  globalThis.localStorage = {
    getItem: key => data.get(key) ?? null,
    setItem: (key, value) => data.set(key, value)
  }
  const { nextTick } = await import('vue')
  const { useSessions } = await import('../src/composables/useSessions.js')
  const storageKey = 'spring-harness-sessions-interrupted-tools-test'

  const trace = [{ name: 'search_papers', status: 'done' }, { name: 'search_papers', status: 'interrupted' }]
  const store = useSessions('interrupted-tools-test')
  store.currentMessages.value.push({
    id: 'message-1', role: 'ai', content: '(已停止生成)', trace, agentStatus: '已停止'
  })
  await nextTick()

  const saved = JSON.parse(data.get(storageKey))
  assert.deepEqual(saved[0].messages[0].trace, trace)

  const restored = useSessions('interrupted-tools-test')
  assert.deepEqual(restored.currentMessages.value[0].trace, trace)
  assert.deepEqual(toolTotals(restored.currentMessages.value[0]),
    { requested: 2, succeeded: 1, failed: 0, interrupted: 1, known: true })
})
