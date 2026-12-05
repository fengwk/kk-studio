import assert from 'node:assert/strict'
import test from 'node:test'

import { ALL_CASES, getCase } from '../run-matrix.mjs'
import { cases as syncCases } from '../cases/config-sync.mjs'
import { cases as environmentCardCases } from '../cases/environment-install-config.mjs'

const CASE_IDS = [
  'config_sync.inventory_contract',
  'config_sync.provider_roundtrip_same_name',
  'config_sync.import_precheck_and_partial_confirmation',
  'config_sync.environment_identity_and_token',
  'config_sync.daemon_config_hard_invalid_precheck',
  'config_sync.system_settings_separate_admin_contract',
]

test('Config Sync L1 inventory matches the current user and administrator contracts', () => {
  // Config Sync cases must remain free, registered L1 cases with current paths and contract descriptions.
  const syncCaseIds = syncCases.map((entry) => entry.id)
  assert.deepEqual(syncCaseIds, CASE_IDS)
  for (const id of CASE_IDS) {
    const entry = getCase(id)
    assert.ok(entry, `case ${id} should be found via getCase`)
    assert.ok(ALL_CASES.includes(entry), `case ${id} should be in ALL_CASES`)
    assert.equal(entry.level, 'L1', `case ${id} must remain L1`)
    assert.deepEqual(Array.from(entry.requires), [], `case ${id} must not require paid models or optional tools`)
    assert.match(entry.docs, /\/api\/(me\/config-sync|platform\/config-sync\/system-settings)/,
      `case ${id} documentation must describe the current API`)
  }
  assert.ok(ALL_CASES.indexOf(environmentCardCases.at(-1)) < ALL_CASES.indexOf(syncCases[0]))
  assert.ok(ALL_CASES.every((entry) => entry.requires instanceof Set))
  assert.equal(new Set(ALL_CASES.map((entry) => entry.id)).size, ALL_CASES.length)
  assert.throws(() => getCase('unknown.case'), /unknown case: unknown.case/)
})

test('Config Sync test inventory covers non-overwrite and no-secret guarantees', () => {
  const provider = getCase('config_sync.provider_roundtrip_same_name').docs
  assert.match(provider, /不含凭据/)
  assert.match(provider, /keepExisting/)
  assert.match(provider, /不推进版本/)

  const partial = getCase('config_sync.import_precheck_and_partial_confirmation').docs
  assert.match(partial, /credentialsRequired/)
  assert.match(partial, /allowPartial=true/)

  const environment = getCase('config_sync.environment_identity_and_token').docs
  assert.match(environment, /不含 UUID/)
  assert.match(environment, /MCP env\/headers/)

  const system = getCase('config_sync.system_settings_separate_admin_contract').docs
  assert.match(system, /kk-studio-system-settings-v1/)
  assert.match(system, /allowedPrivateDestinations/)
})
