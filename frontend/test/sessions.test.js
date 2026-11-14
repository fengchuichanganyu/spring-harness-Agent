import test from 'node:test'
import assert from 'node:assert/strict'
import { nextTick } from 'vue'

test('unified entry starts empty and never imports legacy PPO messages', async () => {
  const data = new Map()
  globalThis.window = {}
  globalThis.localStorage = {
    getItem: key => data.get(key) ?? null,
    setItem: (key, value) => data.set(key, value),
    removeItem: key => data.delete(key)
  }
  const old = { id: 'old-chat', title: 'PPO', messages: [{ role: 'ai', content: 'PPO 的旧回答' }],
    createdAt: Date.now(), updatedAt: Date.now() }
  data.set('spring-harness-sessions', JSON.stringify([old]))
  data.set('spring-harness-current-session', old.id)

  const { useSessions } = await import('../src/composables/useSessions.js')
  const legacy = useSessions('legacy')
  const unified = useSessions('unified')
  const agent = useSessions('agent')
  assert.equal(legacy.currentMessages.value[0].content, 'PPO 的旧回答')
  assert.deepEqual(unified.currentMessages.value, [])
  assert.equal(unified.currentSession.value.paperScope, 'AUTO')
  assert.deepEqual(agent.currentMessages.value, [])

  unified.currentMessages.value.push({ role: 'user', content: '总结 BERT' })
  await nextTick()
  assert.equal(legacy.currentMessages.value[0].content, 'PPO 的旧回答')
  assert.deepEqual(agent.currentMessages.value, [])
  assert.equal(JSON.parse(data.get('spring-harness-sessions-unified'))[0].messages[0].content, '总结 BERT')

  const previousId = unified.currentSessionId.value
  unified.createSession()
  assert.deepEqual(unified.currentMessages.value, [])
  unified.switchSession(previousId)
  assert.equal(unified.currentMessages.value[0].content, '总结 BERT')
  assert.equal(useSessions('unified').currentMessages.value[0].content, '总结 BERT')
  const second = unified.createSession()
  assert.equal(second.paperScope, 'AUTO')
  unified.currentMessages.value.push({ role: 'user', content: 'Transformer 方法' })
  await nextTick()
  assert.notEqual(second.id, previousId)
  assert.equal(unified.currentMessages.value[0].content, 'Transformer 方法')
  unified.switchSession(previousId)
  assert.equal(unified.currentMessages.value[0].content, '总结 BERT')
  unified.deleteSession(second.id)
  await nextTick()
  assert.equal(useSessions('unified').sessions.value.some(s => s.id === second.id), false)
})
