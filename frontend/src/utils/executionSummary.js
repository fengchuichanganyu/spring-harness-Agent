// Persist only displayable counters from the runtime execution snapshot.
// Never persist the full snapshot (tool call logs, schemas, etc.).
function finiteOrNull(value) {
  return Number.isFinite(value) ? value : null
}

function count(value) {
  return Number.isFinite(value) ? value : 0
}

export function buildExecutionSummary(execution, evidence) {
  if (!execution || typeof execution !== 'object') return null
  const tools = execution.tools
  if (!tools || typeof tools !== 'object') return null

  let requested = 0
  let succeeded = 0
  let failed = 0
  for (const entry of Object.values(tools)) {
    requested += count(entry?.requested)
    succeeded += count(entry?.succeeded)
    failed += count(entry?.failed)
  }

  const mcpStatus = execution.diagnostics?.mcpDiscovery?.status
  const mcpEntry = tools.arxiv_search_papers
  return {
    toolRequested: requested,
    toolSucceeded: succeeded,
    toolFailed: failed,
    evidenceCount: Array.isArray(evidence) ? evidence.length : null,
    localEvidenceFragments: finiteOrNull(execution.localEvidenceFragments),
    vectorQueries: finiteOrNull(execution.vectorQueries),
    rerankCalls: finiteOrNull(execution.rerankCalls),
    mcpCalls: mcpStatus ? count(mcpEntry?.requested) : null
  }
}
