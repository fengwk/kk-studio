import assert from 'node:assert/strict'
import test from 'node:test'

import { assertDecimalVersion, canonicalId } from '../lib/http.mjs'

const LONG_MAX = '9223372036854775807'
/** 2^53 + 1：Number 无法精确表达，是「用 Number 造 stale 版本」丢精度的边界。 */
const ABOVE_SAFE_INTEGER = '9007199254740993'

test('canonicalId keeps exact positive Java long strings and rejects coercion', () => {
  for (const id of ['1', ABOVE_SAFE_INTEGER, LONG_MAX]) assert.equal(canonicalId(id), id)
  for (const id of ['0', '01', '-1', '1\n', '9223372036854775808', '00000000-0000-4000-8000-000000000001', 1, 1n, ['1'], null]) {
    assert.throws(() => canonicalId(id), /canonical positive decimal Java long string/)
  }
})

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
