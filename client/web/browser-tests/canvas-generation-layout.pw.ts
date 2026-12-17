import type { Page } from '@playwright/test'
import fs from 'node:fs'
import path from 'node:path'
import { expect, test } from './fixture'
import { checks, identity, locales } from './workbench-review/checks'

for (const locale of locales) {
  test('workbench review function ' + locale, identity('function', locale), async ({ page }, info) => {
    await page.setViewportSize(locale === 'en-US' ? { width: 1440, height: 900 } : { width: 390, height: 844 })
    const review = await checks(page, info, 'function')
    const url = '/browser-tests/canvas-generation-harness.html?locale=' + locale
    await page.goto(url + '&crop')
    const panel = page.locator('.generation-panel')
    await review.checkpoint('crop', async () => {
      await expect(panel.getByText(locale === 'en-US' ? 'Crop image' : '裁剪图片', { exact: true })).toHaveCount(1)
      await expect(panel.getByRole('textbox', { name: /提示词|^Prompt$/ })).toHaveCount(0)
      await panel.getByRole('button', { name: /输入图像|Input image/ }).click()
      await page.getByRole('option', { name: /source.png/ }).click()
      await expect(page.locator('#scheduled-output')).toContainText('"source"')
      for (const key of ['x', 'y', 'width', 'height']) await expect(panel.getByLabel(key, { exact: true }).first()).toBeVisible()
    })
    await page.goto(url)
    await review.checkpoint('prompt', async () => {
      const prompt = panel.getByRole('textbox', { name: /提示词|^Prompt$/ })
      await prompt.fill('Landscape')
      await expect(page.locator('#scheduled-output')).toContainText('Landscape')
    })
  })
}

/** 截图路径：显式给 KK_SLICE_SHOTS 时写到该目录，否则走 Playwright 输出目录。 */
function shotPath(name: string): string {
  const dir = process.env.KK_SLICE_SHOTS
  if (!dir) {
    return test.info().outputPath(name)
  }
  fs.mkdirSync(dir, { recursive: true })
  return path.join(dir, name)
}

/** JSON 通道的双语文案：原因说明与编辑器可访问名都取自同一本地化层。 */
const JSON_COPY = {
  'zh-CN': {
    reason: '入参 prompt 包含非字符串结构，已进入完整 JSON 模式以防止数据丢失。',
    jsonArgs: '参数 JSON',
    pending: '无法读取本地未决记录，请核实运行后再继续。',
  },
  'en-US': {
    reason: 'The prompt argument is not a plain string, so the full JSON configuration is used to keep the data.',
    jsonArgs: 'Parameter JSON',
    pending: 'Could not read the local unsettled record. Verify the run before continuing.',
  },
} as const
type JsonCopyLocale = keyof typeof JSON_COPY

test.describe('Canvas generation panel localized JSON reason', () => {
  for (const locale of ['zh-CN', 'en-US'] as const) {
    for (const viewport of [
      { width: 1440, height: 900 },
      { width: 390, height: 844 },
    ] as const) {
      test(`raw JSON mode explains why the full configuration is used for ${locale} at ${viewport.width}x${viewport.height}`, async ({
        page,
      }) => {
        await page.setViewportSize(viewport)
        await page.goto(`/browser-tests/canvas-generation-harness.html?mode=raw&locale=${locale}`)

        const panel = page.locator('.generation-panel')
        await expect(panel).toBeVisible()
        const copy = JSON_COPY[locale as JsonCopyLocale]
        // 原因说明是本地化的角色 alert，不是硬编码中文。
        await expect(panel.getByRole('alert')).toHaveText(copy.reason)
        await expect(panel.getByRole('textbox', { name: copy.jsonArgs })).toBeVisible()
        await page.screenshot({
          path: shotPath(`canvas-json-reason-${locale}-${viewport.width}x${viewport.height}.png`),
        })
      })

      test(`explains unreadable local run records in ${locale} at ${viewport.width}x${viewport.height}`, async ({ page }) => {
        await page.setViewportSize(viewport)
        await seedCorruptPendingRecord(page)
        await page.goto(`/browser-tests/canvas-generation-harness.html?locale=${locale}`)
        await expect(page.getByTestId('local-pending-error')).toContainText(JSON_COPY[locale].pending)
        await page.screenshot({ path: shotPath(`canvas-pending-record-${locale}-${viewport.width}x${viewport.height}.png`) })
      })
    }
  }
})

async function seedCorruptPendingRecord(page: Page) {
  await page.addInitScript(() => {
    localStorage.setItem(
      `kk-studio.canvas.pending-run:${JSON.stringify(['user-1', '8d3b8a2e-4b9f-4c5d-9e6f-1a2b3c4d5e6f', '00000000-0000-4000-8000-000000000009'])}`,
      'invalid-json',
    )
  })
}

test('discarding a corrupt pending record uses the shared confirmation', async ({ page }, testInfo) => {
  await page.setViewportSize({ width: 360, height: 740 })
  await seedCorruptPendingRecord(page)
  await page.goto('/browser-tests/canvas-generation-harness.html')
  const discard = page.getByTestId('discard-pending-btn')
  await discard.click()
  const confirm = page.getByRole('alertdialog', { name: '确认放弃未决记录' })
  await expect(confirm.getByText('这不会撤销服务端运行，核实后再继续')).toBeVisible()
  await expect(confirm.getByRole('button', { name: '取消' })).toBeFocused()
  await page.screenshot({ path: testInfo.outputPath('canvas-discard-mobile.png') })
  await page.keyboard.press('Escape')
  await expect(confirm).toHaveCount(0)
  await expect(discard).toBeFocused()
  await discard.click()
  await confirm.getByRole('button', { name: '确认放弃' }).click()
  await expect(page.getByTestId('local-pending-error')).toHaveCount(0)
})

test.describe('Canvas Generation Panel Real Browser Layout Regression', () => {
  test('Standard desktop layout: renders prompt textarea, attached reference chips, candidate buttons, parameter controls, and expansion toggle', async ({
    page,
  }) => {
    await page.setViewportSize({ width: 1440, height: 900 })
    await page.goto('/browser-tests/canvas-generation-harness.html')

    const panel = page.locator('.generation-panel')
    await expect(panel).toBeVisible()

    // 1. 验证面板头部：模型标题、就绪状态、展开/收起按钮
    await expect(panel.locator('.generation-panel-head').getByText('Image Generator Pro')).toBeVisible()
    await expect(panel.locator('.generation-panel-head').getByText('就绪')).toBeVisible()
    const expandBtn = panel.getByRole('button', { name: '展开面板' })
    await expect(expandBtn).toBeVisible()

    // 2. 验证提示词多行输入框几何尺寸与原样文本
    const promptTextarea = panel.getByRole('textbox', { name: '提示词' })
    await expect(promptTextarea).toBeVisible()
    await expect(promptTextarea).toHaveValue('A scenic landscape with golden sunrise over misty mountains')
    const promptBox = (await promptTextarea.boundingBox())!
    expect(promptBox.width).toBeGreaterThanOrEqual(280)
    expect(promptBox.height).toBeGreaterThanOrEqual(40)

    // 3. 验证独立引用挂载芯片与候选栏
    const attachedChip = panel.locator('.generation-attached-chip')
    await expect(attachedChip).toBeVisible()
    await expect(attachedChip).toContainText('@Source Photo_0')
    const deleteRefBtn = attachedChip.getByRole('button', { name: /删除/ })
    await expect(deleteRefBtn).toBeVisible()

    // 4. 验证候选资源栏
    const candidateBtn = panel.locator('.generation-reference')
    await expect(candidateBtn).toBeVisible()
    await expect(candidateBtn).toContainText('@Source Photo_0')

    // 5. 验证参数控件：比例下拉与数量数字输入框
    // 比例使用共享 Select：选中值以 data-value 暴露，无原生 value。
    const ratioSelect = panel.getByLabel('比例')
    await expect(ratioSelect).toBeVisible()
    await expect(ratioSelect).toHaveAttribute('data-value', '16:9')

    const countInput = panel.getByLabel('数量')
    await expect(countInput).toBeVisible()
    await expect(countInput).toHaveValue('2')

    // 6. 验证面板展开与收起尺寸切换
    const initialBox = (await panel.boundingBox())!
    await expandBtn.click()
    await expect(panel).toHaveClass(/expanded/)
    const expandedBox = (await panel.boundingBox())!
    expect(expandedBox.width).toBeGreaterThan(initialBox.width)

    const collapseBtn = panel.getByRole('button', { name: '收起面板' })
    await collapseBtn.click()
    await expect(panel).not.toHaveClass(/expanded/)
    const collapsedBox = (await panel.boundingBox())!
    expect(collapsedBox.width).toBeLessThan(expandedBox.width)
  })

  test('Mobile viewport (360x740): panel fits within mobile width without horizontal blowout', async ({
    page,
  }) => {
    await page.setViewportSize({ width: 360, height: 740 })
    await page.goto('/browser-tests/canvas-generation-harness.html')

    const panel = page.locator('.generation-panel')
    await expect(panel).toBeVisible()

    const promptTextarea = panel.getByRole('textbox', { name: '提示词' })
    await expect(promptTextarea).toBeVisible()

    // 验证面板与输入框在 360px 宽度下不发生水平破框
    const panelBox = (await panel.boundingBox())!
    expect(panelBox.width).toBeLessThanOrEqual(360)
    const controls = panel.locator('.generation-controls')
    expect(await controls.evaluate(el => el.scrollWidth <= el.clientWidth + 1)).toBe(true)
    const model = (await panel.getByLabel('函数', { exact: true }).boundingBox())!
    const ratio = (await panel.getByLabel('比例').boundingBox())!
    expect(ratio.y).toBeGreaterThanOrEqual(model.y + model.height)
    await expect(panel.locator('label.generation-prompt-label')).toBeVisible()
  })

  test('Raw JSON mode: displays explicit alert banner, full JSON editor with raw data, and no silent overwrite', async ({
    page,
  }) => {
    await page.setViewportSize({ width: 1440, height: 900 })
    await page.goto('/browser-tests/canvas-generation-harness.html')

    // 切换至包含非字符串 prompt 结构的 Raw 模式
    await page.locator('#btn-mode-raw').click()

    const panel = page.locator('.generation-panel')
    await expect(panel).toBeVisible()

    // 1. 验证显式提示条出现，告知进入完整 JSON 模式
    const alert = panel.getByRole('alert')
    await expect(alert).toBeVisible()
    await expect(alert).toContainText('入参 prompt 包含非字符串结构')

    // 2. 验证显示完整 JSON 配置多行文本域，且未清空原始 prompt 对象
    const rawTextarea = panel.getByRole('textbox', { name: '参数 JSON' })
    await expect(rawTextarea).toBeVisible()
    const val = await rawTextarea.inputValue()
    const parsed = JSON.parse(val)
    expect(parsed.prompt).toEqual({ segments: [{ type: 'TEXT', text: 'custom object prompt' }] })
    expect(parsed.ratio).toBe('16:9')

    // 3. 验证输入合法修改后更新输出
    await rawTextarea.fill(JSON.stringify({ prompt: 'updated raw prompt', ratio: '1:1' }, null, 2))
    const output = page.locator('#scheduled-output')
    await expect(output).toBeVisible()
    await expect(output).toContainText('updated raw prompt')
  })

  test('native canvas controls keep their zero-specificity baseline and the shared compact icon actions keep 28px', async ({
    page,
  }) => {
    await page.setViewportSize({ width: 1440, height: 900 })
    await page.goto('/browser-tests/canvas-generation-harness.html')

    const panel = page.locator('.generation-panel')
    await expect(panel).toBeVisible()

    // 头部动作使用共享 IconButton：28px 紧凑点击区，没有被 feature 重置覆盖。
    const actions = panel.locator('.generation-panel-actions .icon-button')
    expect(await actions.count()).toBe(2)
    const actionBox = (await actions.first().boundingBox())!
    expect(Math.round(actionBox.width)).toBe(28)
    expect(Math.round(actionBox.height)).toBe(28)

    // 原生 canvas 按钮（引用候选、芯片删除）继续得到基线 border/background 归零，
    // `:where()` 只降低特异度，不放弃 UA 归零职责，也不回退几何。
    const baseline = await panel
      .locator('.generation-reference')
      .first()
      .evaluate((element) => {
        const style = getComputedStyle(element)
        const box = element.getBoundingClientRect()
        return {
          borderWidth: style.borderTopWidth,
          borderStyle: style.borderTopStyle,
          background: style.backgroundColor,
          cursor: style.cursor,
          width: Math.round(box.width),
          display: style.display,
        }
      })
    expect(baseline.borderWidth).toBe('0px')
    expect(baseline.borderStyle).toBe('none')
    expect(baseline.background).toBe('rgba(0, 0, 0, 0)')
    expect(baseline.cursor).toBe('pointer')
    expect(baseline.display).toBe('grid')
    expect(baseline.width).toBe(62)

    const chipButton = await panel
      .locator('.generation-attached-chip button')
      .first()
      .evaluate((element) => {
        const style = getComputedStyle(element)
        return { borderWidth: style.borderTopWidth, background: style.backgroundColor }
      })
    expect(chipButton.borderWidth).toBe('0px')
    expect(chipButton.background).toBe('rgba(0, 0, 0, 0)')
  })
})
