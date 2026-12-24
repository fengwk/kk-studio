import { mkdirSync } from 'node:fs'
import { resolve } from 'node:path'
import type { Page } from '@playwright/test'
import { test, expect } from './fixture'

const reportsDir = process.env.KK_LAYOUT_REPORTS_DIR
  ?? resolve(new URL('.', import.meta.url).pathname, '../../../reports/layout')

/** 时间戳视觉矩阵截图目录；未设置时不落盘，只在仓库外生成。 */
const timestampShotsDir = process.env.KK_DEBUG_EVENTS_SHOTS_DIR

async function expectSinglePreviewScroll(page: Page) {
  // 结构摘要完整自然高度，仅整列纵向滚动，不使用 50cqh 的嵌套滚动区。
  const metrics = await page.locator('.thread-debug-summary-body').evaluate((el) => ({
    overflowY: getComputedStyle(el).overflowY,
    scrollHeight: el.scrollHeight,
    clientHeight: el.clientHeight,
    columnOverflow: getComputedStyle(el.closest('.thread-debug-col-preview')!).overflowY,
  }))
  expect(metrics.overflowY).toBe('visible')
  expect(metrics.scrollHeight).toBeLessThanOrEqual(metrics.clientHeight + 1)
  expect(metrics.columnOverflow).toBe('auto')
}

/**
 * 事件行的三列事实必须各占其位：时间完整可读、徽标不压住时间、摘要仍有宽度。
 *
 * 断言用 Range 取时间文字的真实绘制范围——元素盒子在窄列里可能仍是整列宽，
 * 只有文字的绘制矩形能证明它没有溢进徽标下面。
 */
async function expectEventRowFactsReadable(page: Page) {
  const rows = page.locator('.thread-event')
  expect(await rows.count()).toBeGreaterThan(0)

  const metrics = await rows.evaluateAll((elements) =>
    elements.map((element) => {
      const time = element.querySelector<HTMLElement>('.thread-event-time')
      const badge = element.querySelector<HTMLElement>('.thread-event-badge')
      const summary = element.querySelector<HTMLElement>('.thread-event-summary')
      if (time == null || badge == null || summary == null) {
        return null
      }
      const box = (target: Element | Range) => {
        const rect = target.getBoundingClientRect()
        return { left: rect.left, right: rect.right, width: rect.width }
      }
      const textRange = document.createRange()
      textRange.selectNodeContents(time)
      return {
        text: time.textContent ?? '',
        timeBox: box(time),
        textBox: box(textRange),
        badgeBox: box(badge),
        summaryWidth: summary.getBoundingClientRect().width,
        clipped: time.scrollWidth > time.clientWidth + 1,
      }
    }),
  ) as Array<{
    text: string
    timeBox: { left: number; right: number; width: number }
    textBox: { left: number; right: number; width: number }
    badgeBox: { left: number; right: number; width: number }
    summaryWidth: number
    clipped: boolean
  } | null>

  for (const row of metrics) {
    expect(row, 'every event row renders time, badge and summary').not.toBeNull()
    // 时间是事件的绝对定位依据，必须完整呈现而不是截断。
    expect(row!.text).toMatch(/^\d{4}-\d{2}-\d{2} \d{2}:\d{2}:\d{2}$/)
  }

  const rendered = metrics.filter((row) => row != null)
  const clipped = rendered.filter((row) => row.clipped)
  expect(clipped, `时间被裁切的事件行：${describeRows(clipped)}`).toEqual([])

  // 时间文字的真实绘制范围不得越出自己的列，也不得与类型徽标重叠。
  const escaping = rendered.filter(
    (row) =>
      row.textBox.left < row.timeBox.left - 0.5 || row.textBox.right > row.timeBox.right + 0.5,
  )
  expect(escaping, `时间文字溢出时间列：${describeRows(escaping)}`).toEqual([])

  const covered = rendered.filter((row) => row.textBox.right > row.badgeBox.left + 0.5)
  expect(covered, `时间被类型徽标遮挡：${describeRows(covered)}`).toEqual([])

  const collapsed = rendered.filter((row) => row.summaryWidth <= 0)
  expect(collapsed, `摘要被挤成零宽：${describeRows(collapsed)}`).toEqual([])
}

/** 失败时只摘要前几行，避免整列事件把报错撑爆。 */
function describeRows(rows: Array<{ text: string }>): string {
  return rows
    .slice(0, 3)
    .map((row) => row.text)
    .concat(rows.length > 3 ? [`…共 ${rows.length} 行`] : [])
    .join(' | ')
}

test.describe('Responsive Debug Layout Real React Component Regression', () => {
  // Case 1: 1920x900 宽桌面 (宽面板 >= 1100px)
  test('1920x900 wide layout: bounded preview/history and remaining detail, independent scroll, no outer overflow', async ({
    page,
  }) => {
    await page.setViewportSize({ width: 1920, height: 900 })
    await page.goto('/browser-tests/debug-harness.html')

    const shell = page.locator('.thread-events-shell')
    await expect(shell).toHaveAttribute('data-layout', 'wide')

    const colPreview = page.locator('.thread-debug-col-preview')
    const colEvents = page.locator('.thread-debug-col-events')
    const colDetail = page.locator('.thread-debug-col-detail')
    const composer = page.locator('[data-testid="pane-main-composer"]')
    const tabs = page.locator('.thread-debug-tabs')

    // 1. 宽屏下 tabs 必须隐藏（被 suppressed）
    await expect(tabs).toHaveCount(0)

    // 2. 三列必须同时可见
    await expect(colPreview).toBeVisible()
    await expect(colEvents).toBeVisible()
    await expect(colDetail).toBeVisible()

    // 宽面板三列等宽并排
    const boxPreview = (await colPreview.boundingBox())!
    const boxEvents = (await colEvents.boundingBox())!
    const boxDetail = (await colDetail.boundingBox())!

    expect(boxPreview.width).toBeCloseTo(boxEvents.width, 1)
    expect(boxEvents.width).toBeCloseTo(boxDetail.width, 1)
    expect(boxPreview.width + boxEvents.width + boxDetail.width).toBeCloseTo((await shell.boundingBox())!.width, 0)

    // 4. 断言外框无纵向及横向滚动 (overflow hidden)
    const shellScroll = await shell.evaluate((el) => ({
      scrollHeight: el.scrollHeight,
      clientHeight: el.clientHeight,
      scrollWidth: el.scrollWidth,
      clientWidth: el.clientWidth,
    }))
    expect(shellScroll.scrollHeight).toBeLessThanOrEqual(shellScroll.clientHeight + 1)
    expect(shellScroll.scrollWidth).toBeLessThanOrEqual(shellScroll.clientWidth + 1)

    // 5. 各列唯一纵向滚动验证
    const summaryBody = page.locator('.thread-debug-summary-body')
    const summaryScrollBefore = await summaryBody.evaluate((el) => el.scrollTop)
    const eventsList = page.locator('.thread-events')
    const eventsScrollBefore = await eventsList.evaluate((el) => el.scrollTop)
    const detailScrollBefore = await colDetail.evaluate((el) => el.scrollTop)
    expect(summaryScrollBefore).toBe(0)

    // 滚动预览整列，摘要自身不产生滚动。
    await summaryBody.evaluate((el) => {
      el.scrollTop = 50
    })
    expect(await summaryBody.evaluate((el) => el.scrollTop)).toBe(0)
    await colPreview.evaluate((el) => { el.scrollTop = 50 })
    expect(await colPreview.evaluate((el) => el.scrollTop)).toBeGreaterThan(0)
    // 其他两列滚动不受影响
    expect(await eventsList.evaluate((el) => el.scrollTop)).toBe(eventsScrollBefore)
    expect(await colDetail.evaluate((el) => el.scrollTop)).toBe(detailScrollBefore)

    // 滚动 Events 列表
    await eventsList.evaluate((el) => {
      el.scrollTop = 200
    })
    expect(await eventsList.evaluate((el) => el.scrollTop)).toBeGreaterThan(0)
    expect(await colDetail.evaluate((el) => el.scrollTop)).toBe(detailScrollBefore)

    // 选中一个事件并滚动 Detail 列
    await page.locator('.thread-event').first().click()
    await expect(colDetail.locator('.thread-event-detail')).toBeVisible()

    await colDetail.evaluate((el) => {
      el.scrollTop = 100
    })
    expect(await colDetail.evaluate((el) => el.scrollTop)).toBeGreaterThan(0)

    await expectSinglePreviewScroll(page)
    const payload = colDetail.locator('.thread-event-detail-payload')
    const payloadMetrics = await payload.evaluate((el) => ({
      overflowX: getComputedStyle(el).overflowX,
      scrollWidth: el.scrollWidth,
      clientWidth: el.clientWidth,
    }))
    expect(payloadMetrics.overflowX).toBe('auto')
    expect(payloadMetrics.scrollWidth).toBeGreaterThan(payloadMetrics.clientWidth)
    expect(await colDetail.evaluate((el) => el.scrollWidth - el.clientWidth)).toBeLessThanOrEqual(1)

    // 7. 底部 Composer 驻留且可用
    const composerBox = (await composer.boundingBox())!
    expect(composerBox.y + composerBox.height).toBeLessThanOrEqual(900)
    expect(composerBox.y).toBeGreaterThan(boxPreview.y + boxPreview.height - 2)

    const composerInput = page.locator('[data-testid="pane-main-composer-input"]')
    await composerInput.fill('测试任务指令')
    expect(await composerInput.inputValue()).toBe('测试任务指令')

    // 8. 预览列展示结构摘要、模型与环境，不渲染已删除的分区与动作
    await colPreview.evaluate((el) => { el.scrollTop = 0 })
    await expect(colPreview.getByText('请求历史摘要 · JSON')).toBeVisible()
    await expect(colPreview.getByText('MiniMax-M2.7 (default)')).toBeVisible()
    await expect(colPreview.getByText('dev-node', { exact: true })).toHaveClass('ui-badge is-neutral')
    await expect(colPreview.getByRole('button')).toHaveCount(0)

    // 9. 保存截图
    await colDetail.evaluate((el) => { el.scrollTop = 0 })
    await page.screenshot({ path: resolve(reportsDir, 'debug-wide-1920x900.png') })
    await page.screenshot({ path: resolve(reportsDir, 'debug-polish-wide.png') })
  })

  // Case 2: 3834x681 超宽矮窗口
  test('3834x681 ultrawide short layout: three equal width columns without squishing composer', async ({
    page,
  }) => {
    await page.setViewportSize({ width: 3834, height: 681 })
    await page.goto('/browser-tests/debug-harness.html')

    const colPreview = page.locator('.thread-debug-col-preview')
    const colEvents = page.locator('.thread-debug-col-events')
    const colDetail = page.locator('.thread-debug-col-detail')
    const composer = page.locator('[data-testid="pane-main-composer"]')

    // 宽屏三列等宽并排
    const boxPreview = (await colPreview.boundingBox())!
    const boxEvents = (await colEvents.boundingBox())!
    const boxDetail = (await colDetail.boundingBox())!

    expect(boxPreview.width).toBeCloseTo(boxEvents.width, 1)
    expect(boxEvents.width).toBeCloseTo(boxDetail.width, 1)

    // 外层容器无滚动
    const shell = page.locator('.thread-events-shell')
    const shellScroll = await shell.evaluate((el) => ({
      scrollHeight: el.scrollHeight,
      clientHeight: el.clientHeight,
    }))
    expect(shellScroll.scrollHeight).toBeLessThanOrEqual(shellScroll.clientHeight + 1)

    // Composer 位于底部且可见可用
    const composerBox = (await composer.boundingBox())!
    expect(composerBox.y + composerBox.height).toBeLessThanOrEqual(681)
    await expect(page.locator('[data-testid="pane-main-composer-submit"]')).toBeVisible()

    // 保存截图
    await page.screenshot({ path: resolve(reportsDir, 'debug-ultrawide-3834x681.png') })
  })

  // Case 3: 954x934 窄窗口自适应、Tabs 切换与焦点流转
  test('954x934 narrow layout: tabs switch cleanly, single column full width, detail activation on click and focus restoration', async ({
    page,
  }) => {
    await page.setViewportSize({ width: 954, height: 934 })
    await page.goto('/browser-tests/debug-harness.html')

    const shell = page.locator('.thread-events-shell')
    await expect(shell).toHaveAttribute('data-layout', 'narrow')

    const tabs = page.locator('.thread-debug-tabs')
    await expect(tabs).toBeVisible()

    // 默认展示事件列表单列
    const colEvents = page.locator('.thread-debug-col-events')
    const colPreview = page.locator('.thread-debug-col-preview')
    const colDetail = page.locator('.thread-debug-col-detail')

    await expect(colEvents).toBeVisible()
    await expect(colPreview).toBeHidden()
    await expect(colDetail).toBeHidden()

    // 事件列占满可用宽度
    const boxEvents = (await colEvents.boundingBox())!
    expect(boxEvents.width).toBeGreaterThan(900)

    // 1. 点击事件项：自动激活详情页签，不渲染 entry 标题或关闭按钮，焦点安全落到详情面板
    const targetEvent = page.locator('.thread-event').nth(2)
    await targetEvent.click()

    await expect(colDetail).toBeVisible()
    await expect(colEvents).toBeHidden()
    const boxDetail = (await colDetail.boundingBox())!
    expect(boxDetail.width).toBeGreaterThan(900)

    await expect(colDetail.locator('h3')).toHaveCount(0)
    await expect(colDetail.getByRole('button', { name: /关闭事件详情|Close event detail/ })).toHaveCount(0)
    const detailPanel = colDetail.locator('.thread-event-detail')
    await expect(detailPanel).toBeFocused()

    // 2. 按 Escape 关闭详情：回退到事件列表，且焦点恢复至具有键盘交互的 listbox（非不可 focus 的 option div）
    await page.keyboard.press('Escape')
    await expect(colEvents).toBeVisible()
    await expect(colDetail).toBeHidden()
    const eventsList = page.locator('.thread-events')
    await expect(eventsList).toBeFocused()

    // 3. 预览列整体滚动，展示结构摘要且没有遗留的检查器入口
    await page.getByRole('tab', { name: /请求预览|Request Preview/ }).click()
    await expect(colPreview).toBeVisible()
    await expectSinglePreviewScroll(page)
    await expect(colPreview.getByText(/请求历史摘要 · JSON|Request History Summary · JSON/)).toBeVisible()
    await expect(colPreview.getByRole('button')).toHaveCount(0)
    await expect(colDetail).toBeHidden()

    // 保存截图
    await page.screenshot({ path: resolve(reportsDir, 'debug-narrow-954x934.png') })
    await page.screenshot({ path: resolve(reportsDir, 'debug-polish-narrow.png') })
  })

  // Case 4: 移动端单列整体滚动且无横向溢出
  test('360x740 mobile layout: no horizontal overflow and one preview scroll owner', async ({
    page,
  }) => {
    await page.setViewportSize({ width: 360, height: 740 })
    await page.goto('/browser-tests/debug-harness.html')

    const tabs = page.locator('.thread-debug-tabs')
    await expect(tabs).toBeVisible()

    const shell = page.locator('.thread-events-shell')
    const shellScroll = await shell.evaluate((el) => ({
      scrollWidth: el.scrollWidth,
      clientWidth: el.clientWidth,
    }))
    expect(shellScroll.scrollWidth).toBeLessThanOrEqual(shellScroll.clientWidth + 1)

    // 切到预览页签检查滚动归属
    await page.getByRole('tab', { name: /请求预览|Request Preview/ }).click()
    await expectSinglePreviewScroll(page)
    const planning = page.locator('.thread-debug-col-preview')
    expect(await planning.evaluate((el) => el.scrollWidth - el.clientWidth)).toBeLessThanOrEqual(1)
    await expect(planning.getByText('MiniMax-M2.7 (default)')).toBeVisible()
    await expect(planning.getByText('dev-node', { exact: true })).toHaveClass('ui-badge is-neutral')
    await page.getByRole('tab', { name: '事件' }).click()
    await page.locator('.thread-event').first().click()
    const detail = page.locator('.thread-debug-col-detail')
    expect(await detail.evaluate((el) => el.scrollWidth - el.clientWidth)).toBeLessThanOrEqual(1)
    const payload = detail.locator('.thread-event-detail-payload')
    expect(await payload.evaluate((el) => el.scrollWidth)).toBeGreaterThan(await payload.evaluate((el) => el.clientWidth))

    const composerInput = page.locator('[data-testid="pane-main-composer-input"]')
    await expect(composerInput).toBeVisible()

    await page.screenshot({ path: resolve(reportsDir, 'debug-mobile-360x740.png') })
  })

  // Case 5: 1920x1080 大窗口内 480 宽 pane (严格按容器实际宽度判定，非 window viewport)
  test('480px pane inside 1920x1080 window: must use narrow tab layout based on container width', async ({
    page,
  }) => {
    await page.setViewportSize({ width: 1920, height: 1080 })
    await page.goto('/browser-tests/debug-harness.html?paneWidth=480px')

    const shell = page.locator('.thread-events-shell')
    await expect(shell).toHaveAttribute('data-layout', 'narrow')

    const tabs = page.locator('.thread-debug-tabs')
    const colEvents = page.locator('.thread-debug-col-events')
    const colPreview = page.locator('.thread-debug-col-preview')

    await expect(tabs).toBeVisible()
    await expect(colEvents).toBeVisible()
    await expect(colPreview).toBeHidden()

    const boxEvents = (await colEvents.boundingBox())!
    expect(boxEvents.width).toBeGreaterThan(450)
    expect(boxEvents.width).toBeLessThanOrEqual(480)

    await page.screenshot({ path: resolve(reportsDir, 'debug-pane-480px.png') })
  })

  // Case 6: 动态 Pane 容器 Resize 切换 (wide -> narrow -> wide)
  test('dynamic container resize smoothly transitions layoutMode and preserves selection', async ({
    page,
  }) => {
    await page.setViewportSize({ width: 1400, height: 900 })
    await page.goto('/browser-tests/debug-harness.html')

    const shell = page.locator('.thread-events-shell')
    await expect(shell).toHaveAttribute('data-layout', 'wide')

    // 在宽模式下选择一个事件
    const firstEvent = page.locator('.thread-event').first()
    await firstEvent.click()
    await expect(page.locator('.thread-event-detail')).toBeVisible()

    // 动态缩窄容器至 750px
    await page.locator('[data-testid="test-controls"]').evaluate((el) => {
      ;(el as HTMLElement).style.display = 'flex'
    })
    await page.locator('[data-testid="btn-resize-narrow"]').click()

    // ResizeObserver 监听到宽度变化，自动切为 narrow 模式
    await expect(shell).toHaveAttribute('data-layout', 'narrow')
    // 选中的事件详情依然保持展示
    await expect(page.locator('.thread-debug-col-detail')).toBeVisible()
    await expect(page.locator('.thread-event-detail')).toBeVisible()

    // 再动态恢复容器至 1250px
    await page.locator('[data-testid="btn-resize-wide"]').click()
    await expect(shell).toHaveAttribute('data-layout', 'wide')
    // 恢复为三列，选中详情依旧可见
    await expect(page.locator('.thread-debug-col-preview')).toBeVisible()
    await expect(page.locator('.thread-debug-col-events')).toBeVisible()
    await expect(page.locator('.thread-debug-col-detail')).toBeVisible()
  })

  // Case 7: 真实 WAI-ARIA Tabs 键盘导航 (Roving tabIndex)
  test('WAI-ARIA roving tabIndex and keyboard navigation across narrow tabs', async ({
    page,
  }) => {
    await page.setViewportSize({ width: 800, height: 800 })
    await page.goto('/browser-tests/debug-harness.html')

    const previewTab = page.getByRole('tab', { name: '请求预览' })
    const eventsTab = page.getByRole('tab', { name: '事件' })
    const detailTab = page.getByRole('tab', { name: '详情' })

    // 初始处于事件 tab，聚焦它
    await eventsTab.focus()
    await expect(eventsTab).toBeFocused()
    await expect(eventsTab).toHaveAttribute('tabindex', '0')
    await expect(previewTab).toHaveAttribute('tabindex', '-1')
    await expect(detailTab).toHaveAttribute('tabindex', '-1')

    // 按 ArrowRight 移动到 detailTab
    await page.keyboard.press('ArrowRight')
    await expect(detailTab).toBeFocused()
    await expect(detailTab).toHaveAttribute('aria-selected', 'true')
    await expect(detailTab).toHaveAttribute('tabindex', '0')
    await expect(eventsTab).toHaveAttribute('tabindex', '-1')

    // 按 Home 键跳到第一个 tab（请求预览）
    await page.keyboard.press('Home')
    await expect(previewTab).toBeFocused()
    await expect(previewTab).toHaveAttribute('aria-selected', 'true')
    await expect(previewTab).toHaveAttribute('tabindex', '0')

    // 按 End 键跳到最后一个 tab（详情）
    await page.keyboard.press('End')
    await expect(detailTab).toBeFocused()
    await expect(detailTab).toHaveAttribute('aria-selected', 'true')

    // 按 ArrowLeft 回到事件 tab
    await page.keyboard.press('ArrowLeft')
    await expect(eventsTab).toBeFocused()
    await expect(eventsTab).toHaveAttribute('aria-selected', 'true')
  })

  // Case 8: 多 Pane 分屏 ID 隔离与局部 Escape 互不干扰
  test('multiple split panes isolate IDs and handle Escape locally without cross-pane interference', async ({
    page,
  }) => {
    await page.setViewportSize({ width: 2560, height: 900 })
    await page.goto('/browser-tests/debug-harness.html?multi=1')

    const pane1 = page.locator('[data-testid="pane-1"]')
    const pane2 = page.locator('[data-testid="pane-2"]')

    await expect(pane1).toBeVisible()
    await expect(pane2).toBeVisible()

    // 验证两 pane 内部基于 React useId 生成的 DOM ID 完全独立隔离
    const pane1FirstEventId = await pane1.locator('.thread-event').first().getAttribute('id')
    const pane2FirstEventId = await pane2.locator('.thread-event').first().getAttribute('id')

    expect(pane1FirstEventId).toBeTruthy()
    expect(pane2FirstEventId).toBeTruthy()
    expect(pane1FirstEventId).not.toBe(pane2FirstEventId)

    // 在 Pane 1 中选中事件
    await pane1.locator('.thread-event').first().click()
    await expect(pane1.locator('.thread-event-detail')).toBeVisible()
    // Pane 2 此时未选中事件，显示无选中占位
    await expect(pane2.locator('[data-testid="thread-debug-placeholder"]')).toBeVisible()

    // 在 Pane 1 内部按 Escape 键关闭详情
    await pane1.locator('.thread-event-detail').focus()
    await page.keyboard.press('Escape')

    // Pane 1 详情关闭，显示占位
    await expect(pane1.locator('[data-testid="thread-debug-placeholder"]')).toBeVisible()
    // Pane 2 状态完全不受影响
    await expect(pane2.locator('[data-testid="thread-debug-placeholder"]')).toBeVisible()
  })

  // Case 9: 高度变化不能重新引入摘要嵌套滚动
  test('viewport height resize from 681px to 1100px preserves natural summary height and column scrolling', async ({
    page,
  }) => {
    await page.goto('/browser-tests/debug-harness.html')

    const heights = [681, 750, 850, 950, 1100]
    for (const h of heights) {
      await page.setViewportSize({ width: 1400, height: h })

      await expectSinglePreviewScroll(page)
    }
  })

  for (const width of [1400, 800]) {
    test(`first model-output selection, re-entry restoration and explicit close survive background refresh (${width}px)`, async ({ page }) => {
      await page.setViewportSize({ width, height: 900 })
      await page.goto('/browser-tests/debug-harness.html?viewState=1')
      await expect(page.locator('[data-event-id="ev-46"]')).toHaveAttribute('aria-selected', 'true')
      if (width < 1100) {
        await expect(page.getByLabel('事件详情')).toBeFocused()
        await page.getByRole('tab', { name: '事件', exact: true }).click()
        // 即使存在选中详情，roving 导航也不能被详情自动聚焦打断。
        await page.keyboard.press('ArrowRight')
        await expect(page.getByRole('tab', { name: '详情', exact: true })).toBeFocused()
        await page.keyboard.press('ArrowLeft')
      }
      const row = page.locator('[data-event-id="ev-2"]')
      await row.click()
      const events = page.locator('.thread-events')
      if (width < 1100) {
        await page.getByRole('tab', { name: '事件', exact: true }).click()
        // 页签重新显示时会贴底。用真实滚轮退出跟随，再切走保存阅读位置。
        await events.hover()
        await expect.poll(() => events.evaluate((el) => el.scrollHeight - el.clientHeight - el.scrollTop)).toBe(0)
        await page.mouse.wheel(0, await events.evaluate((el) => 97 - el.scrollTop))
        await expect(events).toHaveAttribute('data-following', 'false')
        await expect.poll(() => events.evaluate((el) => el.scrollTop)).toBe(97)
      } else {
        await events.evaluate((el) => { el.scrollTop = 97 })
      }
      await page.getByRole('button', { name: 'Conversation', exact: true }).click()
      await expect(page.locator('.thread-events-shell')).toHaveCount(0)
      await page.getByRole('button', { name: 'Debug', exact: true }).click()
      await expect(row).toHaveAttribute('aria-selected', 'true')
      if (width < 1100) await page.getByRole('tab', { name: '事件', exact: true }).click()
      await expect.poll(() => events.evaluate((el) => el.scrollTop)).toBe(97)
      if (width < 1100) await page.getByRole('tab', { name: '详情', exact: true }).click()
      await page.locator('.thread-event-detail').focus()
      await page.keyboard.press('Escape')
      await page.getByRole('button', { name: 'Refresh history' }).click()
      await expect(page.locator('[role="option"][aria-selected="true"]')).toHaveCount(0)
      await page.getByRole('button', { name: 'Conversation', exact: true }).click()
      await page.getByRole('button', { name: 'Debug', exact: true }).click()
      await expect(page.locator('[role="option"][aria-selected="true"]')).toHaveCount(0)
      if (width < 1100) await page.getByRole('tab', { name: '详情', exact: true }).click()
      await expect(page.getByTestId('thread-debug-placeholder')).toBeVisible()
    })
  }

  test('1100px container boundary switches between bounded columns and tabs without overflow', async ({ page }) => {
    await page.setViewportSize({ width: 1280, height: 900 })
    await page.goto('/browser-tests/debug-harness.html?paneWidth=1101px')
    const shell = page.locator('.thread-events-shell')
    expect(await shell.evaluate((el) => el.clientWidth)).toBe(1100)
    await expect(shell).toHaveAttribute('data-layout', 'wide')
    expect(await shell.evaluate((el) => el.scrollWidth - el.clientWidth)).toBeLessThanOrEqual(1)
    await page.getByTestId('pane-main').evaluate((el) => { el.style.width = '1100px' })
    await expect(shell).toHaveAttribute('data-layout', 'narrow')
    expect(await shell.evaluate((el) => el.clientWidth)).toBe(1099)
    await expect(page.getByRole('tablist')).toBeVisible()
    expect(await shell.evaluate((el) => el.scrollWidth - el.clientWidth)).toBeLessThanOrEqual(1)
  })

  test('390px mobile viewport: narrow layout with tabs and no horizontal overflow', async ({ page }) => {
    await page.setViewportSize({ width: 390, height: 844 })
    await page.goto('/browser-tests/debug-harness.html')

    const shell = page.locator('.thread-events-shell')
    await expect(shell).toHaveAttribute('data-layout', 'narrow')
    await expect(page.locator('.thread-debug-tabs')).toBeVisible()

    const shellScroll = await shell.evaluate((el) => ({
      scrollWidth: el.scrollWidth,
      clientWidth: el.clientWidth,
    }))
    expect(shellScroll.scrollWidth).toBeLessThanOrEqual(shellScroll.clientWidth + 1)
  })

  test('1280px desktop viewport: wide layout with three equal width columns', async ({ page }) => {
    await page.setViewportSize({ width: 1280, height: 800 })
    await page.goto('/browser-tests/debug-harness.html')

    const shell = page.locator('.thread-events-shell')
    await expect(shell).toHaveAttribute('data-layout', 'wide')
    await expect(page.locator('.thread-debug-tabs')).toHaveCount(0)

    const colPreview = page.locator('.thread-debug-col-preview')
    const colEvents = page.locator('.thread-debug-col-events')
    const colDetail = page.locator('.thread-debug-col-detail')

    const boxPreview = (await colPreview.boundingBox())!
    const boxEvents = (await colEvents.boundingBox())!
    const boxDetail = (await colDetail.boundingBox())!

    expect(boxPreview.width).toBeCloseTo(boxEvents.width, 1)
    expect(boxEvents.width).toBeCloseTo(boxDetail.width, 1)
    expect(boxPreview.width + boxEvents.width + boxDetail.width).toBeCloseTo((await shell.boundingBox())!.width, 0)
  })

  for (const locale of ['zh-CN', 'en-US'] as const) {
    for (const viewport of [
      { width: 1440, height: 900, name: '1440x900' },
      { width: 390, height: 844, name: '390x844' },
    ]) {
      test(`idle thread shows neutral placeholder without alert (${locale} ${viewport.name})`, async ({
        page,
      }) => {
        await page.setViewportSize({ width: viewport.width, height: viewport.height })
        await page.goto(`/browser-tests/debug-harness.html?locale=${locale}&idle=1`)
        if (viewport.width < 1100) {
          await page.getByRole('tab', {
            name: locale === 'en-US' ? 'Request Preview' : '请求预览',
          }).click()
        }

        await expect(page.locator('.thread-debug-summary-body')).toHaveCount(0)
        const preview = page.locator('.thread-debug-col-preview')
        await expect(preview.locator('[role="alert"]')).toHaveCount(0)
        await expect(preview.getByText(locale === 'en-US' ? 'No request summary' : '暂无请求摘要')).toBeVisible()
        await expect(preview.getByText(locale === 'en-US' ? 'Model' : '模型')).toBeVisible()
        await expect(preview.getByText(locale === 'en-US' ? 'Environment' : '环境')).toBeVisible()
        await expect(preview.getByText('dev-node', { exact: true })).toHaveCount(1)
        await expect(preview.getByText('MiniMax-M2.7 (default)')).toHaveCount(1)
        const shell = page.locator('.thread-events-shell')
        expect(await shell.evaluate((el) => el.scrollWidth - el.clientWidth)).toBeLessThanOrEqual(1)
      })

      test(`historical request preview shows structural summary and recorded time (${locale} ${viewport.name})`, async ({
        page,
      }) => {
        await page.setViewportSize({ width: viewport.width, height: viewport.height })
        await page.goto(`/browser-tests/debug-harness.html?locale=${locale}`)
        await page.locator('.thread-event').nth(5).click()
        await page.getByTestId('historical-request-preview').click()

        const panel = page.getByTestId('thread-debug-historical-preview')
        await expect(panel.getByTestId('preview-request-body')).toContainText('"contentCount": 1')
        await expect(panel).toContainText(locale === 'en-US' ? 'Recorded at' : '记录时间')
        await expect(panel).toContainText(/\d{4}-\d{2}-\d{2} \d{2}:\d{2}/)
        await expect(panel).not.toContainText('HISTORICAL_REQUEST_PREVIEW')
        await expect(panel).not.toContainText('This summary describes the recorded history')
        const shell = page.locator('.thread-events-shell')
        expect(await shell.evaluate((el) => el.scrollWidth - el.clientWidth)).toBeLessThanOrEqual(1)
      })
    }
  }

  // 审查发现：58px 固定时间列容不下完整时间戳，文字溢到徽标下面，读成「2026-11-2[ROOT]1:16」。
  for (const locale of ['zh-CN', 'en-US'] as const) {
    for (const viewport of [
      { width: 1440, height: 900, name: '1440x900' },
      { width: 390, height: 844, name: '390x844' },
    ]) {
      test(`event column keeps timestamps complete and clear of type badges (${locale} ${viewport.name})`, async ({
        page,
      }) => {
        await page.setViewportSize({ width: viewport.width, height: viewport.height })
        await page.goto(`/browser-tests/debug-harness.html?locale=${locale}`)

        const list = page.locator('.thread-events')
        await expect(list).toBeVisible()
        await expectEventRowFactsReadable(page)

        // 时间列变宽不能把事件列表或外层壳推成横向滚动。
        expect(await list.evaluate((el) => el.scrollWidth - el.clientWidth)).toBeLessThanOrEqual(1)
        const shell = page.locator('.thread-events-shell')
        expect(await shell.evaluate((el) => el.scrollWidth - el.clientWidth)).toBeLessThanOrEqual(1)

        if (timestampShotsDir) {
          mkdirSync(timestampShotsDir, { recursive: true })
          await page.screenshot({
            path: resolve(timestampShotsDir, `debug-events-${locale}-${viewport.name}.png`),
          })
        }
      })
    }
  }
})
