// AUTO is a UI-only default. The API receives only ALL, SELECTED or NONE.
export const SESSION_SCOPE_SCHEMA = 2

export function normalizeSessionScope(session) {
  if (session.scopeSchemaVersion >= SESSION_SCOPE_SCHEMA) return session
  const ids = [...(session.docIds || [])]
  // A legacy NONE cannot reveal whether it was the default or an explicit choice,
  // even if stale selected IDs remain in the saved session.
  const unknown = session.paperScope === 'NONE' || (!session.paperScope && !ids.length)
  return {
    ...session,
    paperScope: unknown ? 'NONE' : (session.paperScope || 'SELECTED'),
    scopeSchemaVersion: SESSION_SCOPE_SCHEMA,
    scopeSource: unknown ? 'legacy_unconfirmed' : 'legacy_explicit',
    scopeNeedsConfirmation: unknown
  }
}

export function confirmSessionScope(session, scope, ids = []) {
  if (!['AUTO', 'SELECTED', 'ALL', 'NONE'].includes(scope)) throw new Error('未知的论文范围')
  if (scope === 'SELECTED' && !ids.length) throw new Error('请选择论文')
  session.paperScope = scope
  session.docIds = scope === 'SELECTED' ? [...ids] : []
  session.scopeSchemaVersion = SESSION_SCOPE_SCHEMA
  session.scopeSource = 'user'
  session.scopeNeedsConfirmation = false
}

export function resolvePaperScope(scope, selectedIds, resources) {
  const ids = [...new Set(selectedIds || [])]
  const availableIds = [...new Set(resources.filter(item => item.retrievable).map(item => item.docId))]
  if (scope === 'SELECTED') {
    if (!ids.length) throw new Error('请选择至少一篇可检索论文')
    const available = new Set(resources.filter(item => item.retrievable).map(item => item.docId))
    if (ids.some(id => !available.has(id))) throw new Error('所选论文不可检索，请刷新论文列表')
    return Object.freeze({ paperScope: 'SELECTED', docIds: Object.freeze(ids), scopeDocIdsSnapshot: Object.freeze([]) })
  }
  if (scope === 'NONE') return Object.freeze({ paperScope: 'NONE', docIds: Object.freeze([]), scopeDocIdsSnapshot: Object.freeze([]) })
  if (scope === 'ALL') return Object.freeze({ paperScope: 'ALL', docIds: Object.freeze([]), scopeDocIdsSnapshot: Object.freeze(availableIds) })
  if (scope === 'AUTO') return Object.freeze({
    paperScope: availableIds.length ? 'ALL' : 'NONE',
    docIds: Object.freeze([]), scopeDocIdsSnapshot: Object.freeze(availableIds)
  })
  throw new Error('未知的论文范围')
}

// Only ALL carries a library snapshot. SELECTED uses docIds; NONE has no papers.
export function requestPaperScopeFields(scopeSnapshot) {
  const fields = { paperScope: scopeSnapshot.paperScope, docIds: [...scopeSnapshot.docIds] }
  if (scopeSnapshot.paperScope === 'ALL')
    fields.scopeDocIdsSnapshot = [...scopeSnapshot.scopeDocIdsSnapshot]
  return fields
}

export function applyUploadedPaper(sessions, initiatingSessionId, docId) {
  const session = sessions.find(item => item.id === initiatingSessionId)
  const scope = session?.paperScope || (session?.docIds?.length ? 'SELECTED' : 'AUTO')
  if (!session || scope !== 'SELECTED') return null
  session.docIds = [...new Set([...(session.docIds || []), docId])]
  return [...session.docIds]
}

export function createLatestResourceGate() {
  let latest = 0
  return {
    begin: () => ++latest,
    isCurrent: generation => generation === latest
  }
}
