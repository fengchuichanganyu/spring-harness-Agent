import test from 'node:test'
import assert from 'node:assert/strict'
import { nextTick } from 'vue'
import { confirmSessionScope, normalizeSessionScope, resolvePaperScope } from '../src/utils/paperScope.js'

test('legacy NONE with stale IDs stays restricted until confirmed', () => {
  const old = normalizeSessionScope({ paperScope: 'NONE', docIds: ['a1b2c3d4'] })
  assert.equal(old.scopeNeedsConfirmation, true)
  assert.equal(old.paperScope, 'NONE')
  assert.deepEqual(resolvePaperScope(old.paperScope, old.docIds,
    [{ docId: 'a1b2c3d4', retrievable: true }]).docIds, [])
})

test('legacy NONE waits for confirmation and a choice survives reload', async () => {
  const data = new Map()
  globalThis.window = {}
  globalThis.localStorage = {
    getItem: key => data.get(key) ?? null,
    setItem: (key, value) => data.set(key, value),
    removeItem: key => data.delete(key)
  }
  data.set('spring-harness-sessions-unified', JSON.stringify([{ id: 'old', title: '旧会话',
    messages: [], paperScope: 'NONE', docIds: [], createdAt: Date.now(), updatedAt: Date.now() }]))
  const { useSessions } = await import('../src/composables/useSessions.js')
  const first = useSessions('unified')
  assert.equal(first.currentSession.value.paperScope, 'NONE')
  assert.equal(first.currentSession.value.scopeNeedsConfirmation, true)
  confirmSessionScope(first.currentSession.value, 'NONE')
  await nextTick()
  const second = useSessions('unified')
  assert.equal(second.currentSession.value.paperScope, 'NONE')
  assert.equal(second.currentSession.value.scopeNeedsConfirmation, false)
  assert.equal(second.currentSession.value.scopeSource, 'user')
  const newSession = second.createSession()
  assert.equal(newSession.paperScope, 'AUTO')
  assert.equal(newSession.scopeNeedsConfirmation, false)
})
