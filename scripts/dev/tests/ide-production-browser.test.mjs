import assert from 'node:assert/strict'
import test from 'node:test'
import { assertExpiredReload } from '../../../server/web/src/test/resources/fun/fengwk/kkstudio/web/environment/ide/ide-production-browser.mjs'

test('expired workbench reload requires a missing binding, not a failed gateway', () => {
  assertExpiredReload({ status: () => 401 })
  for (const status of [500, 409, 200]) {
    assert.throws(() => assertExpiredReload({ status: () => status }), { name: 'HttpStatusError', status })
  }
  assert.throws(() => assertExpiredReload(null))
})
