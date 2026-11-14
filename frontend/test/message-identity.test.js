import test from 'node:test'
import assert from 'node:assert/strict'
import { createMessageId, createRequestId, ensureMessageIds } from '../src/utils/ids.js'

test('created message IDs are unique', () => {
  const ids = new Set(Array.from({ length: 100 }, () => createMessageId()))
  assert.equal(ids.size, 100)
})

test('request IDs remain UUID-shaped without crypto.randomUUID', () => {
  const descriptor = Object.getOwnPropertyDescriptor(globalThis, 'crypto')
  Object.defineProperty(globalThis, 'crypto', { value: {}, configurable: true })
  try {
    assert.match(createRequestId(), /^[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}$/)
  } finally {
    if (descriptor) Object.defineProperty(globalThis, 'crypto', descriptor)
  }
})

test('legacy messages receive stable IDs across reloads', () => {
  const first = [{ role: 'user', content: 'q' }, { role: 'ai', content: 'a' }]
  const second = [{ role: 'user', content: 'q' }, { role: 'ai', content: 'a' }]
  ensureMessageIds(first, 'session-1')
  ensureMessageIds(second, 'session-1')
  assert.deepEqual(first.map(message => message.id), second.map(message => message.id))
  assert.equal(new Set(first.map(message => message.id)).size, first.length)
  assert.match(first[0].id, /^legacy-session-1-0$/)
})

test('existing IDs are preserved, duplicates and blanks are repaired', () => {
  const messages = [
    { id: 'keep-me', role: 'user', content: 'one' },
    { id: 'keep-me', role: 'ai', content: 'two' },
    { id: '   ', role: 'user', content: 'three' },
    { role: 'ai', content: 'four' }
  ]
  ensureMessageIds(messages, 'session-2')
  assert.equal(messages[0].id, 'keep-me')
  assert.equal(new Set(messages.map(message => message.id)).size, messages.length)
  assert.equal(messages[1].content, 'two')
  assert.equal(messages[2].content, 'three')
})

test('content is untouched during migration', () => {
  const messages = [{ role: 'ai', content: '原文', evidence: [{ chunkId: 'c1' }] }]
  ensureMessageIds(messages, 'session-3')
  assert.equal(messages[0].content, '原文')
  assert.deepEqual(messages[0].evidence, [{ chunkId: 'c1' }])
})
