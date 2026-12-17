import { expect, test } from './fixture'

test.describe('Catalog i18n browser verification', () => {
  test('Model Form: Reasoning effort is conditional, responsive and preserves the draft', async ({
    page,
  }) => {
    // 1. 桌面端 1280x800
    await page.setViewportSize({ width: 1280, height: 800 })
    await page.goto('/browser-tests/catalog-i18n-harness.html')

    const modelTabBtn = page.locator('#tab-model-btn')
    await expect(modelTabBtn).toBeVisible()

    // 新建时推理默认关闭，思考强度不显示。
    const reasoningCheckbox = page.getByRole('checkbox', { name: '推理', exact: true })
    // 共享 Checkbox 的原生 input 只承载可访问性与键盘语义（视觉隐藏），
    // 指针点击必须落在可见的 label 上，与真实用户操作一致。hasText 用锚定正则,
    // 否则「消息级推理强度」也会命中。
    const reasoningToggle = page.locator('label.ui-checkbox', { hasText: /^推理$/ })
    await expect(reasoningToggle).toBeVisible()
    await expect(reasoningCheckbox).not.toBeChecked()

    const effortInput = page.getByLabel('思考强度 1', { exact: true })
    await expect(effortInput).toHaveCount(0)
    await reasoningToggle.click()
    await expect(effortInput).toHaveAttribute('placeholder', '使用模型默认')
    await expect(page.getByRole('button', { name: '帮助：思考强度' })).toBeVisible()

    // 桌面端 editor-grid 2 列布局：预设 ID 与思考强度处于同一水平行
    const variantIdInput = page.getByLabel('预设 ID 1', { exact: true })
    const boxIdDesktop = (await variantIdInput.boundingBox())!
    const boxEffortDesktop = (await effortInput.boundingBox())!
    expect(Math.abs(boxIdDesktop.y - boxEffortDesktop.y)).toBeLessThanOrEqual(4)
    expect(boxEffortDesktop.x).toBeGreaterThan(boxIdDesktop.x + boxIdDesktop.width - 4)

    // 2. 窄屏视口 500x800：editor-grid 响应式断点单列堆叠
    await page.setViewportSize({ width: 500, height: 800 })
    const boxIdNarrow = (await variantIdInput.boundingBox())!
    const boxEffortNarrow = (await effortInput.boundingBox())!
    expect(boxEffortNarrow.y).toBeGreaterThan(boxIdNarrow.y + boxIdNarrow.height - 4)

    // 恢复桌面端视口继续验证草稿保留
    await page.setViewportSize({ width: 1280, height: 800 })

    // 填写思考强度
    await effortInput.fill('high')
    await expect(effortInput).toHaveValue('high')

    // 关闭推理时隐藏字段，再开启时恢复草稿。
    await reasoningToggle.click()
    await expect(reasoningCheckbox).not.toBeChecked()
    await expect(effortInput).toHaveCount(0)

    // 再次开启 Reasoning：输入框恢复可用，草稿值 'high' 完整恢复
    await reasoningToggle.click()
    await expect(reasoningCheckbox).toBeChecked()
    await expect(effortInput).toBeEnabled()
    await expect(effortInput).toHaveValue('high')
  })

})
