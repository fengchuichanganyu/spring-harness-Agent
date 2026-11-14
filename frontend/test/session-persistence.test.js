import test from 'node:test'
import assert from 'node:assert/strict'
import { nextTick } from 'vue'

test('storage quota failure keeps existing conversations and warns once', async () => {
  let warnings = 0
  globalThis.window = { SESSION_EXPIRY_DAYS: 30 }
  globalThis.localStorage = {
    getItem: () => null,
    setItem: () => { throw new DOMException('storage full', 'QuotaExceededError') }
  }
  globalThis.alert = () => { warnings++ }
  const { useSessions } = await import('../src/composables/useSessions.js')
  const sessions = useSessions('quota-test')
  const first = sessions.sessions.value[0].id

  sessions.createSession()
  await nextTick()

  assert.equal(sessions.sessions.value.length, 2)
  assert.ok(sessions.sessions.value.some(session => session.id === first))
  assert.equal(warnings, 1)
})
