import test from 'node:test'
import assert from 'node:assert/strict'
import { createRequestTracker } from '../src/utils/requestLifecycle.js'

function fakeController() {
  return { aborted: false, abort() { this.aborted = true } }
}

test('a late finally cannot clear request B', () => {
  let loading = false
  const tracker = createRequestTracker({ onChange: value => { loading = value } })

  const controllerA = fakeController()
  const requestA = tracker.begin('req-a', controllerA)
  assert.equal(loading, true)

  tracker.cancelActive()
  assert.equal(controllerA.aborted, true)
  assert.equal(loading, false)

  const controllerB = fakeController()
  const requestB = tracker.begin('req-b', controllerB)
  assert.equal(loading, true)

  // A resolves after B started: it must not touch B's state.
  assert.equal(tracker.finish(requestA), false)
  assert.equal(tracker.activeRequest, requestB)
  assert.equal(tracker.activeRequest.requestId, 'req-b')
  assert.equal(controllerB.aborted, false)
  assert.equal(loading, true)

  assert.equal(tracker.finish(requestB), true)
  assert.equal(loading, false)
})

test('consecutive cancels only abort their own controllers', () => {
  let loading = false
  const tracker = createRequestTracker({ onChange: value => { loading = value } })
  const controllerA = fakeController()
  const controllerB = fakeController()

  const requestA = tracker.begin('req-a', controllerA)
  assert.equal(tracker.cancelActive().requestId, 'req-a')
  const requestB = tracker.begin('req-b', controllerB)
  assert.equal(tracker.cancelActive().requestId, 'req-b')

  assert.equal(controllerA.aborted, true)
  assert.equal(controllerB.aborted, true)
  assert.equal(loading, false)
  assert.equal(tracker.finish(requestA), false)
  assert.equal(tracker.finish(requestB), false)
  assert.equal(loading, false)
})

test('cancelling without an active request re-enables sending', () => {
  let loading = false
  const tracker = createRequestTracker({ onChange: value => { loading = value } })
  loading = true
  assert.equal(tracker.cancelActive(), null)
  assert.equal(loading, false)
})
