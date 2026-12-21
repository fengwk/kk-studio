import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import test from 'node:test'

const UI_SMOKE = readFileSync(new URL('../ui-smoke.mjs', import.meta.url), 'utf8')

function caseSource(id, nextId) {
  const start = UI_SMOKE.indexOf(`await run('${id}'`)
  const end = UI_SMOKE.indexOf(`await run('${nextId}'`, start + 1)
  return start >= 0 && end > start ? UI_SMOKE.slice(start, end) : ''
}

const ENVIRONMENT_CASE = caseSource('ui.environments.page_loads', 'ui.canvas.function_fake_flow')
test('ui-smoke asserts active Environment card and management action shapes', () => {
  // 测试意图：活动卡片渲染四项动作、管理模态呈现三项动作，并禁止活动卡片出现删除。
  assert.ok(ENVIRONMENT_CASE, 'ui-smoke must still register the environments page case')
  assert.match(ENVIRONMENT_CASE, /\/settings\/environments/)
  assert.match(ENVIRONMENT_CASE, /collectedLabels\.length === 4 && modalActionLabels\.length === 3 && allLabels\.length === 7/)
  assert.match(ENVIRONMENT_CASE, /Archive Environment/)
  assert.match(ENVIRONMENT_CASE, /allLabels\.filter\(\(label\) => \/归档\|Archive Environment\//)
  assert.match(ENVIRONMENT_CASE, /active environment must not expose Delete/)
})
