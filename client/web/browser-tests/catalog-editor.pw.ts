import { expect, test, type Locator, type Page } from './fixture'

/**
 * Catalog 编辑弹窗的移动端触区、布局与区块导航回归：
 * 44px 命中框、安全区留白、Select portal 选项和窄屏无横向溢出都必须来自真实计算样式；
 * 桌面区块导航、校验错误定位与 Agent 能力管理通过真实弹窗 + 受控提交 fixture 验证。
 */

interface TouchTarget {
  selector: string
  name: string
  width: number
  height: number
}

async function visibleTouchTargets(dialog: Locator): Promise<TouchTarget[]> {
  return dialog.evaluate((card) => {
    const visible = (element: Element) => {
      const rect = element.getBoundingClientRect()
      const style = getComputedStyle(element)
      return rect.width > 0
        && rect.height > 0
        && style.visibility !== 'hidden'
        && style.display !== 'none'
    }
    const selectors = [
      'button',
      'input:not([type="checkbox"]):not([type="radio"]):not([type="hidden"])',
      'textarea',
      'label.ui-checkbox',
    ]
    return selectors.flatMap((selector) =>
      Array.from(card.querySelectorAll(selector))
        .filter(visible)
        .map((element) => {
          const rect = element.getBoundingClientRect()
          return {
            selector,
            name: element.getAttribute('aria-label') ?? element.textContent?.trim().slice(0, 40) ?? '',
            width: rect.width,
            height: rect.height,
          }
        }),
    )
  })
}

function expectTouchTargets(targets: TouchTarget[]) {
  expect(targets.length).toBeGreaterThan(0)
  for (const target of targets) {
    expect(
      target.width,
      `${target.selector} "${target.name}" width`,
    ).toBeGreaterThanOrEqual(43.5)
    expect(
      target.height,
      `${target.selector} "${target.name}" height`,
    ).toBeGreaterThanOrEqual(43.5)
  }
}

async function expectNoHorizontalOverflow(page: Page, body: Locator) {
  expect(await page.evaluate(() =>
    document.documentElement.scrollWidth <= document.documentElement.clientWidth)).toBe(true)
  expect(await body.evaluate((el) => el.scrollWidth <= el.clientWidth)).toBe(true)
}

/** 受控提交 fixture 暴露的计数：onSubmit 只累加，不发生真实提交或跳转。 */
function harnessState(page: Page): Locator {
  return page.locator('[data-testid="harness-state"]')
}

async function expectSubmitCount(page: Page, count: number) {
  await expect(harnessState(page)).toHaveAttribute('data-submit-count', String(count))
}

/** 焦点必须落在 selector 内部；平滑滚动与 focus 都发生在 layout effect 中，因此轮询等待。 */
async function expectFocusedInside(page: Page, selector: string) {
  await expect
    .poll(() => page.evaluate((sel) => document.activeElement?.closest(sel) !== null, selector))
    .toBe(true)
}

test('keeps 44px touch targets, safe-area padding and a scrollable body on narrow catalog dialogs', async ({ page }) => {
  await page.setViewportSize({ width: 390, height: 844 })
  await page.route('**/api/platform/models/capabilities?**', (route) => route.fulfill({ json: {
    promptCacheOptions: [{ retention: 'NONE' }, { retention: 'SHORT' }],
    defaultPromptCacheRetention: 'SHORT',
    promptCacheState: 'CONFIGURABLE',
  } }))
  await page.goto('/browser-tests/catalog-editor-harness.html')

  const dialog = page.getByRole('dialog')
  await expect(dialog.getByRole('button', { name: '提示缓存留存 1' })).toBeEnabled()
  const body = dialog.locator('.modal-body')

  const backdropPadding = await page.locator('.modal-backdrop').evaluate((backdrop) => {
    const style = getComputedStyle(backdrop)
    return [style.paddingTop, style.paddingLeft, style.paddingRight, style.paddingBottom]
  })
  // 窄屏启用共享触区模式：12px 间距叠加 env(safe-area-inset-*)。
  expect(backdropPadding).toEqual(['12px', '12px', '12px', '12px'])

  expectTouchTargets(await visibleTouchTargets(dialog))
  await expectNoHorizontalOverflow(page, body)

  // 现有规则及其覆盖倍率无需额外操作即可编辑。
  const tiers = dialog.locator('.pricing-plan-section').filter({ has: page.getByRole('heading', { name: '服务档', exact: true }) })
  const tierRule = tiers.locator('.pricing-rule-details').first()
  const tierFactor = tierRule.getByRole('textbox', { name: '所有费用项倍率', exact: true })
  await expect(tierFactor).toBeVisible()
  const factorOverrides = tierRule.locator('.pricing-factor-details')
  await expect(factorOverrides.locator('input[inputmode="decimal"]')).toHaveCount(5)
  await expect(factorOverrides.locator('input[inputmode="decimal"]').first()).toBeVisible()

  // 定价表单文案全部来自 i18n，不留缺失 key 占位。
  await expect(dialog).not.toContainText('⟦missing:')

  // 新增规则自动展开，不必再点摘要就能直接编辑。
  await tiers.getByRole('button', { name: '添加服务档', exact: true }).click()
  await expect(tiers.locator('.pricing-rule-details')).toHaveCount(2)
  const addedTierRule = tiers.locator('.pricing-rule-details').nth(1)
  await expect(addedTierRule.getByRole('textbox', { name: '所有费用项倍率', exact: true })).toBeVisible()

  expectTouchTargets(await visibleTouchTargets(tiers))
  await expect(body).toHaveCSS('overflow-y', 'auto')
  expect(await body.evaluate((el) => el.scrollTop)).toBeGreaterThan(0)
  await expect(dialog.getByRole('button', { name: '创建' })).toBeInViewport()

  // Select 的 portal 选项在弹窗内打开时也遵循同一触区。
  await dialog.getByRole('button', { name: '提供商', exact: true }).click()
  const options = page.getByRole('option')
  await expect(options.first()).toBeVisible()
  const optionHeights = await options.evaluateAll((items) =>
    items.map((item) => item.getBoundingClientRect().height))
  expect(optionHeights.every((height) => height >= 43.5)).toBe(true)
  await page.keyboard.press('Escape')
  await expect(page.getByRole('listbox')).toHaveCount(0)

  await tierFactor.scrollIntoViewIfNeeded()
  await page.screenshot({ path: '../../reports/layout/catalog-editor-390.png', fullPage: true })

  await page.setViewportSize({ width: 320, height: 700 })
  await tierFactor.scrollIntoViewIfNeeded()
  expectTouchTargets(await visibleTouchTargets(dialog))
  await expectNoHorizontalOverflow(page, body)
  await page.screenshot({ path: '../../reports/layout/catalog-editor-320.png', fullPage: true })
})

test('shows model sections in one column and reveals preset and pricing errors inline', async ({ page }) => {
  await page.setViewportSize({ width: 1280, height: 900 })
  await page.route('**/api/platform/models/capabilities?**', (route) => route.fulfill({ json: {
    promptCacheOptions: [{ retention: 'NONE' }, { retention: 'SHORT' }],
    defaultPromptCacheRetention: 'SHORT',
    promptCacheState: 'CONFIGURABLE',
  } }))

  // 无目录栏，提交后仍自动定位到正文的内联错误。
  await page.goto('/browser-tests/catalog-editor-harness.html?scenario=model&errors=preset')
  const dialog = page.getByRole('dialog')
  await expect(dialog.getByRole('button', { name: '提示缓存留存 1' })).toBeEnabled()
  const body = dialog.locator('.modal-body')
  await expect(dialog.getByRole('navigation')).toHaveCount(0)
  await expect(dialog.locator('#catalog-section-presets')).toBeVisible()
  expect(await body.evaluate((el) => el.scrollTop)).toBe(0)

  const modelTabBox = (await dialog.getByRole('tab', { name: '模型', exact: true }).boundingBox())!
  expect(modelTabBox.height).toBeGreaterThanOrEqual(31.5)

  const addPresetBtn = dialog.getByRole('button', { name: '添加预设', exact: true })
  const addPresetIconBox = (await addPresetBtn.locator('svg').boundingBox())!
  expect(addPresetIconBox.width).toBeLessThanOrEqual(16.5)
  expect(addPresetIconBox.height).toBeLessThanOrEqual(16.5)

  const moveUpBox = (await dialog.getByRole('button', { name: '上移变体 1', exact: true }).boundingBox())!
  const moveDownBox = (await dialog.getByRole('button', { name: '下移变体 1', exact: true }).boundingBox())!
  const deletePresetBox = (await dialog.getByRole('button', { name: '删除预设', exact: true }).boundingBox())!
  expect(Math.abs(moveUpBox.height - deletePresetBox.height)).toBeLessThanOrEqual(1)
  expect(Math.abs(moveDownBox.height - deletePresetBox.height)).toBeLessThanOrEqual(1)

  const addTtlBtn = dialog.getByRole('button', { name: '添加 TTL 写入价', exact: true })
  const addTtlIconBox = (await addTtlBtn.locator('svg').boundingBox())!
  expect(addTtlIconBox.width).toBeLessThanOrEqual(16.5)
  expect(addTtlIconBox.height).toBeLessThanOrEqual(16.5)

  const ttlRow = dialog.locator('.pricing-ttl-row').first()
  await ttlRow.scrollIntoViewIfNeeded()
  const ttlSecondsBox = (await ttlRow.getByRole('textbox', { name: 'TTL 秒数', exact: true }).boundingBox())!
  const ttlRateBox = (await ttlRow.getByRole('textbox', { name: '缓存写入', exact: true }).boundingBox())!
  const ttlRemoveBox = (await ttlRow.getByRole('button', { name: '删除规则', exact: true }).boundingBox())!
  expect(Math.abs(ttlRemoveBox.y - ttlSecondsBox.y)).toBeLessThanOrEqual(2)
  expect(ttlRemoveBox.x).toBeGreaterThanOrEqual(ttlRateBox.x + ttlRateBox.width - 2)
  await page.screenshot({ path: '../../reports/layout/catalog-editor-desktop-pricing-ttl.png', fullPage: true })
  await body.evaluate((el) => { el.scrollTop = 0 })

  await dialog.getByRole('button', { name: '创建' }).click()
  await expectSubmitCount(page, 1)
  const presetError = dialog.locator('#catalog-section-presets .field-error')
  await expect(presetError).toHaveText('预设 ID 不能重复')
  await expect(presetError).toBeInViewport()
  await expectFocusedInside(page, '#catalog-section-presets')
  expect(await page.evaluate(() => document.activeElement?.classList.contains('field-error'))).toBe(true)
  // 本场景没有外发 banner，正文里只有内联错误。
  await expect(dialog.getByRole('alert')).toHaveCount(0)
  await page.screenshot({ path: '../../reports/layout/catalog-editor-desktop-preset-error.png', fullPage: true })

  // 价格错误：从正文顶部提交后必须滚动到下方价格分组，而不是停在弹窗顶部。
  await page.goto('/browser-tests/catalog-editor-harness.html?scenario=model&errors=price')
  await expect(dialog.getByRole('button', { name: '提示缓存留存 1' })).toBeEnabled()
  expect(await body.evaluate((el) => el.scrollTop)).toBe(0)
  await dialog.getByRole('button', { name: '创建' }).click()
  await expectSubmitCount(page, 1)
  const pricingError = dialog.locator('#catalog-section-pricing .field-error').first()
  await expect(pricingError).toHaveText('请检查价格：填写 0 或正数即可')
  await expect(pricingError).toBeInViewport()
  await expect(dialog.locator('#catalog-section-pricing')).toBeInViewport()
  await expectFocusedInside(page, '#catalog-section-pricing')
  await expect.poll(() => body.evaluate((el) => el.scrollTop)).toBeGreaterThan(0)
  // banner 与内联错误同文时不再重复展示。
  await expect(dialog.getByRole('alert')).toHaveCount(0)
  await page.screenshot({ path: '../../reports/layout/catalog-editor-desktop-price-error.png', fullPage: true })

  // 只有当错误没有内联落点时才回落到 banner。
  await page.goto('/browser-tests/catalog-editor-harness.html?scenario=model&errors=general')
  await expect(dialog.getByRole('button', { name: '提示缓存留存 1' })).toBeEnabled()
  await dialog.getByRole('button', { name: '创建' }).click()
  await expectSubmitCount(page, 1)
  const banner = dialog.getByRole('alert')
  await expect(banner).toHaveText('保存失败，请检查表单后重试')
  await expect(banner).toBeInViewport()
  expect(await page.evaluate(() => document.activeElement?.classList.contains('form-error-banner'))).toBe(true)
})

test('selects CLI permissions and keeps save visible on narrow dialogs', async ({ page }) => {
  await page.setViewportSize({ width: 390, height: 844 })
  await page.goto('/browser-tests/catalog-editor-harness.html?scenario=agent')

  const dialog = page.getByRole('dialog')
  const body = dialog.locator('.modal-body')
  const permissions = dialog.getByRole('group', { name: 'CLI 权限' })

  await expect(dialog.getByRole('heading', { name: '工具 / 子 Agent' })).toBeVisible()
  await expect(dialog.locator('fieldset.capability-picker > legend')).toHaveText([
    '工具', '子 Agent',
  ])
  await expect(permissions.getByRole('checkbox', { checked: true })).toHaveCount(1)
  await expect(dialog.getByRole('navigation')).toHaveCount(0)

  const read = permissions.getByRole('checkbox', { name: '读取' })
  await expect(read).toBeChecked()
  await read.press('Space')
  await expect(permissions.getByRole('checkbox', { checked: true })).toHaveCount(0)
  await permissions.getByText('协作', { exact: true }).click()
  await expect(permissions.getByRole('checkbox', { name: '协作' })).toBeChecked()
  await expect(read).not.toBeChecked()
  await expectSubmitCount(page, 0)
  await expectNoHorizontalOverflow(page, body)
  await page.screenshot({ path: '../../reports/layout/catalog-editor-agent-390.png', fullPage: true })

  // The narrow-screen save action stays reachable below the permissions.
  const save = dialog.getByRole('button', { name: '创建' })
  await expect(save).toBeVisible()
  await expect(save).toBeEnabled()
  await expect(save).toBeInViewport()
  const urlBeforeSave = page.url()
  await save.click()
  await expectSubmitCount(page, 1)
  await expect(dialog).toBeVisible()
  expect(page.url()).toBe(urlBeforeSave)

  // English field labeling remains localized.
  await page.goto('/browser-tests/catalog-editor-harness.html?scenario=agent&locale=en-US')
  await expect(page.getByRole('group', { name: 'CLI permissions' })).toBeVisible()
})

test('scrolls to and focuses an inline capability error on submit', async ({ page }) => {
  await page.setViewportSize({ width: 390, height: 844 })
  await page.goto('/browser-tests/catalog-editor-harness.html?scenario=agent&errors=permissions')

  const dialog = page.getByRole('dialog')

  await expect(dialog.locator('.field-error')).toHaveCount(0)

  await dialog.getByRole('button', { name: '创建' }).click()
  await expectSubmitCount(page, 1)

  // 错误在下方能力区：提交后滚到可见并聚焦。
  const message = 'CLI 权限无效。'
  const permissions = dialog.getByRole('group', { name: 'CLI 权限', exact: true })
  const permissionError = dialog.locator('.field-error').filter({ hasText: message })
  await expect(permissions).toHaveAttribute('aria-invalid', 'true')
  await expect(permissions).toHaveAccessibleDescription(message)
  await expect(permissionError).toHaveText(message)
  await expect(permissionError).toBeVisible()
  await expect(permissionError).toBeInViewport()
  await expect(permissionError).toBeFocused()
  // 与内联错误同文，不再重复弹出 banner。
  await expect(dialog.getByRole('alert')).toHaveCount(0)
  await page.screenshot({ path: '../../reports/layout/catalog-editor-agent-error-expand.png', fullPage: true })
})
