import assert from 'node:assert/strict'
import test from 'node:test'

import { assertDecimalVersion } from '../lib/http.mjs'

const LONG_MAX = '9223372036854775807'
/** 2^53 + 1：Number 无法精确表达，是「用 Number 造 stale 版本」丢精度的边界。 */
const ABOVE_SAFE_INTEGER = '9007199254740993'

test('assertDecimalVersion keeps the canonical non-negative Java long contract', () => {
  for (const accepted of ['0', '1', '9007199254740992', ABOVE_SAFE_INTEGER, LONG_MAX]) {
    assert.doesNotThrow(() => assertDecimalVersion(accepted, 'epoch'), accepted)
  }
  for (const rejected of [
    '01',
    '-1',
    '',
    ' 1',
    '1 ',
    '1.0',
    '9223372036854775808',
    1,
    null,
    undefined,
  ]) {
    assert.throws(
      () => assertDecimalVersion(rejected, 'epoch'),
      /epoch must be a canonical non-negative decimal Java long/,
      JSON.stringify(rejected),
    )
  }
})
