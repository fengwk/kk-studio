import { expect, test, tokenColor } from './fixture'

/**
 * 问卷卡真实浏览器回归：保留 radio/checkbox 语义、键盘操作、统一 16px 指示器尺寸、
 * 柔和选中底色（无突兀外框）与全局 1px --focus 可见焦点。
 */
test.describe('questionnaire card semantics, selection surface and focus ring', () => {
  test('single-choice radio preserves roving focus, soft selected background without outer border, and 1px focus ring', async ({
    page,
  }) => {
    await page.goto('/browser-tests/questionnaire-card-harness.html?locale=zh-CN&state=single')

    const group = page.getByRole('radiogroup', { name: '请选择本次发布窗口' })
    const radios = group.getByRole('radio')
    await expect(radios).toHaveCount(3)

    // Tab 进入单选组第一项，验证全局 1px --border 焦点轮廓且无 box-shadow 替代环。
    await page.keyboard.press('Tab')
    await expect(radios.nth(0)).toBeFocused()
    const focusStyles = await radios.nth(0).evaluate((element) => {
      const style = getComputedStyle(element)
      return {
        outlineStyle: style.outlineStyle,
        outlineWidth: style.outlineWidth,
        outlineOffset: style.outlineOffset,
        outlineColor: style.outlineColor,
        boxShadow: style.boxShadow,
      }
    })
    expect(focusStyles.outlineStyle).toBe('solid')
    expect(focusStyles.outlineWidth).toBe('1px')
    expect(focusStyles.outlineOffset).toBe('1px')
    expect(focusStyles.outlineColor).toBe(await tokenColor(page, '--border'))
    expect(focusStyles.boxShadow).toBe('none')

    // 方向键移动到第二项并用空格选中，选中态使用柔和底色而非外框描边。
    await page.keyboard.press('ArrowDown')
    await expect(radios.nth(1)).toBeFocused()
    await page.keyboard.press('Space')
    await expect(radios.nth(1)).toHaveAttribute('aria-checked', 'true')
    await expect(radios.nth(0)).toHaveAttribute('aria-checked', 'false')

    await expect(radios.nth(1)).toHaveCSS('background-color', await tokenColor(page, '--accent-soft'))
    await expect(radios.nth(1)).toHaveCSS('border-top-color', 'rgba(0, 0, 0, 0)')

    const selectedStyle = await radios.nth(1).evaluate((element) => {
      const indicator = element.querySelector<HTMLElement>('.interaction-option-indicator')!
      const indicatorRect = indicator.getBoundingClientRect()
      const indicatorStyle = getComputedStyle(indicator)
      return {
        indicatorWidth: indicatorRect.width,
        indicatorHeight: indicatorRect.height,
        indicatorBackground: indicatorStyle.backgroundColor,
        indicatorRadius: indicatorStyle.borderTopLeftRadius,
      }
    })

    expect(selectedStyle.indicatorWidth).toBe(16)
    expect(selectedStyle.indicatorHeight).toBe(16)
    expect(selectedStyle.indicatorBackground).toBe(await tokenColor(page, '--accent'))
    expect(selectedStyle.indicatorRadius).toBe('50%')
  })

  test('fenced questionnaire reload survives an unavailable read and preserves its selected draft', async ({ page }, testInfo) => {
    await page.goto('/browser-tests/questionnaire-card-harness.html?locale=zh-CN&state=single&fenced=true')

    const list = page.locator('[data-fenced-list-ready]')
    await expect(list).toHaveAttribute('data-fenced-list-ready', 'true')
    await expect(list).toHaveAttribute('data-fenced-list-reads', '1')

    const radios = page.getByRole('radiogroup', { name: '请选择本次发布窗口' }).getByRole('radio')
    const selectedRadio = radios.nth(1)
    const reload = page.getByRole('button', { name: '重新载入' })
    await expect(selectedRadio).toHaveAttribute('aria-checked', 'true')
    await expect(selectedRadio).toBeDisabled()

    await page.screenshot({ path: testInfo.outputPath('questionnaire-fenced.png') })

    // A failed authoritative read must leave the fence and local selection untouched.
    await reload.click()
    await expect(list).toHaveAttribute('data-fenced-list-reads', '2')
    await expect(selectedRadio).toHaveAttribute('aria-checked', 'true')
    await expect(selectedRadio).toBeDisabled()

    // The next complete read confirms it is still pending, unlocks confirmation, and keeps the draft.
    await reload.click()
    await expect(list).toHaveAttribute('data-fenced-list-reads', '3')
    await expect(page.getByText('此事项的最新状态已重新载入，请重新确认后提交。')).toBeVisible()
    await expect(selectedRadio).toHaveAttribute('aria-checked', 'true')
    await expect(selectedRadio).toBeEnabled()
  })

  test('multi-choice checkbox keeps independent toggle, 16px square indicator, and soft selected surface', async ({
    page,
  }) => {
    await page.goto('/browser-tests/questionnaire-card-harness.html?locale=en-US&state=multi')

    const group = page.getByRole('group')
    const checkboxes = group.getByRole('checkbox')
    await expect(checkboxes).toHaveCount(3)

    await checkboxes.nth(0).click()
    await checkboxes.nth(2).click()
    await page.mouse.move(0, 0)
    await expect(checkboxes.nth(0)).toHaveAttribute('aria-checked', 'true')
    await expect(checkboxes.nth(1)).toHaveAttribute('aria-checked', 'false')
    await expect(checkboxes.nth(2)).toHaveAttribute('aria-checked', 'true')

    await expect(checkboxes.nth(0)).toHaveCSS('background-color', await tokenColor(page, '--accent-soft'))
    await expect(checkboxes.nth(0)).toHaveCSS('border-top-color', 'rgba(0, 0, 0, 0)')

    const metrics = await checkboxes.nth(0).evaluate((element) => {
      const indicator = element.querySelector<HTMLElement>('.interaction-option-indicator')!
      const rect = indicator.getBoundingClientRect()
      const indicatorStyle = getComputedStyle(indicator)
      return {
        width: rect.width,
        height: rect.height,
        indicatorBackground: indicatorStyle.backgroundColor,
        indicatorRadius: indicatorStyle.borderTopLeftRadius,
      }
    })

    expect(metrics.width).toBe(16)
    expect(metrics.height).toBe(16)
    expect(metrics.indicatorBackground).toBe(await tokenColor(page, '--accent'))
    expect(metrics.indicatorRadius).toBe(await checkboxes.nth(0).evaluate(() =>
      getComputedStyle(document.documentElement).getPropertyValue('--radius-xs').trim(),
    ))
  })
})
