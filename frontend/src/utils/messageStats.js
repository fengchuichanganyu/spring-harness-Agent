function count(value) {
  return Number.isFinite(value) ? value : 0
}

/**
 * Tool totals for one message. A persisted executionSummary is authoritative;
 * live execution counters are the next best source; trace statuses are a
 * best-effort fallback. Non-terminal trace entries (running/unknown) are
 * reported as unfinished, never as success or failure.
 */
export function toolTotals(msg) {
  const summary = msg?.executionSummary
  if (summary && Number.isFinite(summary.toolRequested)) {
    return {
      requested: summary.toolRequested,
      succeeded: count(summary.toolSucceeded),
      failed: count(summary.toolFailed),
      interrupted: 0,
      known: true
    }
  }

  const tools = msg?.execution?.tools
  if (tools && typeof tools === 'object') {
    return Object.values(tools).reduce((total, item) => ({
      requested: total.requested + count(item?.requested),
      succeeded: total.succeeded + count(item?.succeeded),
      failed: total.failed + count(item?.failed),
      interrupted: 0,
      known: true
    }), { requested: 0, succeeded: 0, failed: 0, interrupted: 0, known: true })
  }

  const trace = Array.isArray(msg?.trace) ? msg.trace : []
  if (trace.length) {
    const succeeded = trace.filter(item => item?.status === 'done').length
    const failed = trace.filter(item => item?.status === 'failed').length
    return {
      requested: trace.length,
      succeeded,
      failed,
      interrupted: trace.length - succeeded - failed,
      known: true
    }
  }

  return { requested: null, succeeded: null, failed: null, interrupted: null, known: false }
}

/** A stopped request leaves no result for running calls; mark them unfinished, not failed. */
export function markInterruptedToolCalls(trace) {
  if (!Array.isArray(trace)) return trace
  for (const item of trace) {
    if (item?.status === 'running') item.status = 'interrupted'
  }
  return trace
}

export function formatToolTotals(totals) {
  if (!totals?.known) return '工具统计：历史数据未记录'
  const base = `工具请求 ${totals.requested} / 成功 ${totals.succeeded} / 失败 ${totals.failed}`
  return totals.interrupted > 0 ? `${base} / 未完成 ${totals.interrupted}` : base
}

export function formatMetric(value) {
  return Number.isFinite(value) ? String(value) : '未记录'
}

export function formatExecutionSummary(summary) {
  if (!summary) return ''
  return `本地检索片段 ${formatMetric(summary.localEvidenceFragments)} 条 · `
    + `已核实引用 ${formatMetric(summary.evidenceCount)} 条 · `
    + `向量查询 ${formatMetric(summary.vectorQueries)} 次 · `
    + `Rerank ${formatMetric(summary.rerankCalls)} 次 · `
    + `MCP 调用 ${formatMetric(summary.mcpCalls)} 次`
}
