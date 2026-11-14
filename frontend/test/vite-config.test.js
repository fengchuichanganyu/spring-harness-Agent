import test from 'node:test'
import assert from 'node:assert/strict'

test('Vite uses the same backend port for every API proxy', async () => {
  process.env.SERVER_PORT = '8081'
  const { default: config } = await import('../vite.config.js')
  assert.equal(config.server.port, 5175)
  assert.equal(config.server.host, '127.0.0.1')
  for (const path of ['/chat', '/rag', '/models', '/api']) {
    assert.equal(config.server.proxy[path].target, 'http://127.0.0.1:8081')
  }
})
