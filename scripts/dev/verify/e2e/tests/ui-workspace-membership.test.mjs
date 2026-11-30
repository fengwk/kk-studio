import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import test from 'node:test'

test('UI smoke and workspace fixtures use only current Workspace routes and source vocabulary', () => {
  const uiFiles = [
    '../ui-smoke.mjs',
    '../ui/composer-matrix.mjs',
    '../ui/workspace-helpers.mjs',
    '../ui/workspace-contracts.mjs',
  ]
  const combined = uiFiles.map((file) => readFileSync(new URL(file, import.meta.url), 'utf8')).join('\n')

  assert.doesNotMatch(combined, /\/api\/chat-spaces|\/chat-spaces\//)
  assert.doesNotMatch(combined, /CHAT_SPACE|chat-spaces|chat-space/)
  assert.match(combined, /\/api\/workspaces\//)
  const workspaceFactoryCalls = [...combined.matchAll(/createWorkspaceSpace\(apiCtx,\s*\{([\s\S]*?)\}\)/g)]
  assert.ok(workspaceFactoryCalls.length >= 3, 'expected all UI Workspace fixture creation sites')
  for (const [, options] of workspaceFactoryCalls) {
    assert.match(options, /userId\s*[:,]/, 'every UI Workspace fixture must select its member explicitly')
  }
  assert.match(combined, /kind: 'WORKSPACE'/)
  assert.match(combined, /link: `\/workspaces\//)
  assert.match(combined, /workspace-draft:\$\{JSON\.stringify\(\[userId, spaceId, draftId\]\)\}/)
})
