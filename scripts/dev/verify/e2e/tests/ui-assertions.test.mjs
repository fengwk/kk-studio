import assert from 'node:assert/strict'
import test from 'node:test'

import { waitForFooterEnvironment, waitForSettledAssistantText } from '../ui/assertions.mjs'

test('真实 UI 回复断言只读取最终正文并等待 Working 消失', async () => {
  // 测试意图：防止 thinking 复述提示词中的期望文本时，真实模型 UI case 在终态前误报成功。
  const waits = []
  const textLocator = {
    last() {
      return this
    },
    async waitFor(options) {
      waits.push(['text', options])
    },
    async innerText() {
      return '  OK  '
    },
  }
  const workingLocator = {
    async waitFor(options) {
      waits.push(['working', options])
    },
  }
  const scope = {
    locator(selector) {
      if (selector === '.thread-turn-assistant .thread-assistant-text') {
        return textLocator
      }
      if (selector === '.thread-working') {
        return workingLocator
      }
      throw new Error(`unexpected selector: ${selector}`)
    },
  }

  const text = await waitForSettledAssistantText(scope, 1234)

  assert.equal(text, 'OK')
  assert.deepEqual(waits, [
    ['text', { state: 'visible', timeout: 1234 }],
    ['working', { state: 'detached', timeout: 1234 }],
  ])
})

test('会话状态页脚断言等待指定环境名称出现后返回其文本', async () => {
  const events = []
  const filtered = {
    async waitFor(options) {
      events.push(['waitFor', options])
    },
  }
  const envSpan = {
    first() {
      events.push(['first'])
      return this
    },
    filter(options) {
      events.push(['filter', options])
      return filtered
    },
    async innerText() {
      return '  tool-e2e (v1)  '
    },
  }
  const footer = {
    locator(selector) {
      assert.equal(selector, '.thread-status-line span')
      return envSpan
    },
  }

  const text = await waitForFooterEnvironment(footer, 'tool-e2e (v1)', 4321)

  assert.equal(text, 'tool-e2e (v1)')
  assert.equal(events[0][0], 'first')
  assert.equal(events[1][0], 'filter')
  assert.ok(events[1][1].hasText instanceof RegExp)
  assert.equal(events[1][1].hasText.test('tool-e2e (v1)'), true)
  assert.equal(events[1][1].hasText.test('tool-e2e (v1) · unavailable'), false)
  assert.equal(events[1][1].hasText.test('No environment'), false)
  assert.deepEqual(events[2], ['waitFor', { state: 'visible', timeout: 4321 }])
})
