import assert from 'node:assert/strict'
import test from 'node:test'

import { missingUiCapabilities } from '../lib/ui-capabilities.mjs'

test('capability gate skips cases whose flag is absent and allows them when present', () => {
  // 测试意图：锁定 UI 矩阵「旗标 → 能力 → case 选择」契约，避免新增能力时漏判而静默跑错集合。
  assert.deepEqual(missingUiCapabilities({}, {}), [])
  assert.deepEqual(missingUiCapabilities({ requiresTools: true }, { withTools: true }), [])
  assert.deepEqual(missingUiCapabilities({ requiresTools: true }, {}), ['--with-tools'])
})
