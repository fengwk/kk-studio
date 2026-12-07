import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import test from 'node:test'

import { ENVIRONMENT_CARD_ACTIONS } from '../ui/environment-actions.mjs'

const UI_SMOKE = readFileSync(new URL('../ui-smoke.mjs', import.meta.url), 'utf8')

function caseSource(id, nextId) {
  const start = UI_SMOKE.indexOf(`await run('${id}'`)
  const end = UI_SMOKE.indexOf(`await run('${nextId}'`, start + 1)
  return start >= 0 && end > start ? UI_SMOKE.slice(start, end) : ''
}

const ENVIRONMENT_CASE = caseSource('ui.environments.page_loads', 'ui.canvas.function_fake_flow')
const ACTION_NAMES = ['Install', 'Manage', 'Edit', 'Archive']

test('active environment card inventory excludes destructive deletion', () => {
  // 测试意图：活动卡片只提供安装、管理、编辑与归档，删除仅出现在归档资产上。
  assert.deepEqual(ENVIRONMENT_CARD_ACTIONS.map(([name]) => name), ACTION_NAMES)
  assert.equal(new Set(ACTION_NAMES).size, 4)
  assert.ok(!ACTION_NAMES.includes('Delete'))
})

test('environment card action patterns match the live bilingual labels', () => {
  // 测试意图：锁定当前卡片动作的实际中英文标签，避免旧 Install/Uninstall 与 Token 入口复活。
  const patterns = new Map(ENVIRONMENT_CARD_ACTIONS)
  assert.match('安装 / 覆盖', patterns.get('Install'))
  assert.doesNotMatch('卸载', patterns.get('Install'))
  assert.match('管理', patterns.get('Manage'))
  assert.match('编辑配置', patterns.get('Edit'))
  assert.match('Archive Environment', patterns.get('Archive'))
  assert.equal(patterns.has('Delete'), false)
})

test('ui-smoke asserts active Environment card and management action shapes', () => {
  // 测试意图：活动卡片渲染四项动作、管理模态呈现三项动作，并禁止活动卡片出现删除。
  assert.ok(ENVIRONMENT_CASE, 'ui-smoke must still register the environments page case')
  assert.match(ENVIRONMENT_CASE, /\/settings\/environments/)
  assert.match(ENVIRONMENT_CASE, /collectedLabels\.length === 4 && modalActionLabels\.length === 3 && allLabels\.length === 7/)
  assert.match(ENVIRONMENT_CASE, /Archive Environment/)
  assert.match(ENVIRONMENT_CASE, /allLabels\.filter\(\(label\) => \/归档\|Archive Environment\//)
  assert.match(ENVIRONMENT_CASE, /active environment must not expose Delete/)
})
