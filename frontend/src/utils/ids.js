function fallbackUuid() {
  return 'xxxxxxxx-xxxx-4xxx-yxxx-xxxxxxxxxxxx'.replace(/[xy]/g, character => {
    const random = Math.random() * 16 | 0
    return (character === 'x' ? random : (random & 0x3 | 0x8)).toString(16)
  })
}

/** Request IDs must be UUID-shaped because the backend validates X-Request-Id. */
export function createRequestId() {
  if (typeof globalThis.crypto?.randomUUID === 'function') return globalThis.crypto.randomUUID()
  return fallbackUuid()
}

export function createMessageId() {
  if (typeof globalThis.crypto?.randomUUID === 'function') return globalThis.crypto.randomUUID()
  return `msg-${Date.now().toString(36)}-${Math.random().toString(36).slice(2, 10)}`
}

/**
 * Legacy sessions have no message IDs. Assign deterministic IDs so a reload
 * before the next save still produces the same keys. Duplicate or empty IDs
 * are replaced without touching message content.
 */
export function ensureMessageIds(messages, sessionId = 'session') {
  if (!Array.isArray(messages)) return []
  const seen = new Set()
  messages.forEach((message, index) => {
    if (!message || typeof message !== 'object') return
    let id = typeof message.id === 'string' ? message.id.trim() : ''
    if (!id || seen.has(id)) id = `legacy-${sessionId}-${index}`
    let unique = id
    let suffix = 1
    while (seen.has(unique)) unique = `${id}-${suffix++}`
    seen.add(unique)
    if (message.id !== unique) message.id = unique
  })
  return messages
}
