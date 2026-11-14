import test from 'node:test'
import assert from 'node:assert/strict'
import { resolvePaperScope, requestPaperScopeFields, applyUploadedPaper, createLatestResourceGate } from '../src/utils/paperScope.js'

const paper = id => ({ docId: id, retrievable: true })

test('new AUTO session resolves to ALL with current papers', () => {
  const scope = resolvePaperScope('AUTO', [], [paper('a1b2c3d4')])
  assert.equal(scope.paperScope, 'ALL')
  assert.deepEqual(scope.scopeDocIdsSnapshot, ['a1b2c3d4'])
})

test('new AUTO session without retrievable papers resolves to NONE', () => {
  assert.equal(resolvePaperScope('AUTO', [], [{ docId: 'a1b2c3d4', retrievable: false }]).paperScope, 'NONE')
})

test('explicit NONE stays NONE after upload', () => {
  const sessions = [{ id: 'first', paperScope: 'NONE', docIds: [] }]
  assert.equal(applyUploadedPaper(sessions, 'first', 'a1b2c3d4'), null)
  assert.equal(resolvePaperScope(sessions[0].paperScope, sessions[0].docIds, [paper('a1b2c3d4')]).paperScope, 'NONE')
})

test('SELECTED limits the request to explicit available IDs', () => {
  const scope = resolvePaperScope('SELECTED', ['a1b2c3d4'], [paper('a1b2c3d4'), paper('b1c2d3e4')])
  assert.deepEqual(scope.docIds, ['a1b2c3d4'])
  assert.deepEqual(requestPaperScopeFields(scope), { paperScope: 'SELECTED', docIds: ['a1b2c3d4'] })
  assert.throws(() => resolvePaperScope('SELECTED', ['ffffffff'], [paper('a1b2c3d4')]))
})

test('request body sends an ALL snapshot only for ALL', () => {
  const resources = [paper('a1b2c3d4')]
  assert.deepEqual(requestPaperScopeFields(resolvePaperScope('NONE', [], resources)),
    { paperScope: 'NONE', docIds: [] })
  assert.deepEqual(requestPaperScopeFields(resolvePaperScope('ALL', [], resources)),
    { paperScope: 'ALL', docIds: [], scopeDocIdsSnapshot: ['a1b2c3d4'] })
})

test('ALL request snapshot does not change after later upload', () => {
  const resources = [paper('a1b2c3d4')]
  const scope = resolvePaperScope('ALL', [], resources)
  resources.push(paper('b1c2d3e4'))
  assert.deepEqual(scope.scopeDocIdsSnapshot, ['a1b2c3d4'])
  assert.ok(Object.isFrozen(scope.scopeDocIdsSnapshot))
})

test('upload completion updates initiating SELECTED session after a session switch', () => {
  const sessions = [{ id: 'first', paperScope: 'SELECTED', docIds: ['a1b2c3d4'] },
    { id: 'second', paperScope: 'SELECTED', docIds: ['b1c2d3e4'] }]
  applyUploadedPaper(sessions, 'first', 'c1d2e3f4')
  assert.deepEqual(sessions[0].docIds, ['a1b2c3d4', 'c1d2e3f4'])
  assert.deepEqual(sessions[1].docIds, ['b1c2d3e4'])
})

test('A upload and stale resource refresh cannot change B selection', async () => {
  const sessions = [{ id: 'A', paperScope: 'SELECTED', docIds: ['a1b2c3d4'] },
    { id: 'B', paperScope: 'SELECTED', docIds: ['b1c2d3e4'] }]
  let activeSessionId = 'A'
  const gate = createLatestResourceGate()
  const oldGeneration = gate.begin()
  let resolveOld
  const oldRequest = new Promise(resolve => { resolveOld = resolve }).then(items => {
    if (gate.isCurrent(oldGeneration)) return items
    return null
  })
  activeSessionId = 'B'
  const latestGeneration = gate.begin()
  const latestItems = [paper('a1b2c3d4'), paper('b1c2d3e4'), paper('c1d2e3f4')]
  assert.equal(gate.isCurrent(latestGeneration), true)
  applyUploadedPaper(sessions, 'A', 'c1d2e3f4')
  resolveOld([paper('a1b2c3d4')])
  assert.equal(await oldRequest, null)
  assert.equal(activeSessionId, 'B')
  assert.deepEqual(latestItems.map(item => item.docId), ['a1b2c3d4', 'b1c2d3e4', 'c1d2e3f4'])
  assert.deepEqual(sessions[0].docIds, ['a1b2c3d4', 'c1d2e3f4'])
  assert.deepEqual(sessions[1].docIds, ['b1c2d3e4'])
})

test('two completed uploads keep both IDs while older list response is ignored', () => {
  const sessions = [{ id: 'A', paperScope: 'SELECTED', docIds: ['a1b2c3d4'] }]
  const gate = createLatestResourceGate()
  const first = gate.begin()
  applyUploadedPaper(sessions, 'A', 'b1c2d3e4')
  const second = gate.begin()
  applyUploadedPaper(sessions, 'A', 'c1d2e3f4')
  assert.equal(gate.isCurrent(first), false)
  assert.equal(gate.isCurrent(second), true)
  assert.deepEqual(sessions[0].docIds, ['a1b2c3d4', 'b1c2d3e4', 'c1d2e3f4'])
})

test('serialized request bodies match the wire contract for every scope', () => {
  const resources = [paper('a1b2c3d4'), paper('b1c2d3e4')]
  const cases = [
    ['AUTO', [], resources,
      { question: 'q', paperScope: 'ALL', docIds: [], scopeDocIdsSnapshot: ['a1b2c3d4', 'b1c2d3e4'] }],
    ['AUTO', [], [{ docId: 'c1d2e3f4', retrievable: false }],
      { question: 'q', paperScope: 'NONE', docIds: [] }],
    ['ALL', [], resources,
      { question: 'q', paperScope: 'ALL', docIds: [], scopeDocIdsSnapshot: ['a1b2c3d4', 'b1c2d3e4'] }],
    ['ALL', [], [],
      { question: 'q', paperScope: 'ALL', docIds: [], scopeDocIdsSnapshot: [] }],
    ['SELECTED', ['a1b2c3d4'], resources,
      { question: 'q', paperScope: 'SELECTED', docIds: ['a1b2c3d4'] }],
    ['SELECTED', ['a1b2c3d4', 'b1c2d3e4'], resources,
      { question: 'q', paperScope: 'SELECTED', docIds: ['a1b2c3d4', 'b1c2d3e4'] }],
    ['NONE', [], resources,
      { question: 'q', paperScope: 'NONE', docIds: [] }]
  ]

  for (const [scope, ids, list, expected] of cases) {
    const payload = JSON.parse(JSON.stringify({
      question: 'q',
      ...requestPaperScopeFields(resolvePaperScope(scope, ids, list))
    }))
    assert.deepEqual(payload, expected)
    if (expected.paperScope !== 'ALL') {
      assert.equal(Object.hasOwn(payload, 'scopeDocIdsSnapshot'), false)
    }
  }
})
