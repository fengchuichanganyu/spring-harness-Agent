import test from 'node:test'
import assert from 'node:assert/strict'
import { prepareMath } from '../src/utils/math.js'

test('renders inline and block LaTeX while leaving code untouched', () => {
  const math = prepareMath('公式 $E=mc^2$ 和 $$x^2+y^2$$；代码 `price = "$5"`')
  const html = math.restore(math.text)
  assert.match(html, /katex/)
  assert.match(html, /katex-display/)
  assert.match(html, /`price = "\$5"`/)
})

test('untrusted LaTeX cannot create a link', () => {
  const math = prepareMath('$\\href{javascript:alert(1)}{click}$')
  const html = math.restore(math.text)
  assert.doesNotMatch(html, /href="javascript:/)
})
