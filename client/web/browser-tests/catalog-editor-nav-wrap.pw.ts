import { expect, test } from './fixture'

for (const locale of ['zh-CN', 'en-US'] as const) {
  for (const [width, height] of [[1440, 900], [390, 844]] as const) {
    test(`Agent editor sections are stacked in ${locale} at ${width}px`, async ({ page }) => {
      await page.setViewportSize({ width, height })
      await page.goto(`/browser-tests/catalog-editor-harness.html?scenario=agent&locale=${locale}`)
      const dialog = page.getByRole('dialog')
      await expect(dialog.getByRole('navigation')).toHaveCount(0)
      const capabilities = dialog.locator('#catalog-section-capabilities')
      const [tools, skills, subagents] = locale === 'zh-CN'
        ? ['搜索工具', '技能', '搜索子 Agent']
        : ['Search tools', 'Skills', 'Search subagents']
      // Host skill names are entered as ordered tags; only tools and subagents use catalog search.
      await expect(capabilities.getByRole('searchbox')).toHaveCount(2)
      await expect(capabilities.getByRole('searchbox', { name: tools, exact: true })).toBeVisible()
      await expect(capabilities.getByRole('combobox', { name: skills, exact: true })).toBeEditable()
      await expect(capabilities.getByRole('searchbox', { name: subagents, exact: true })).toBeVisible()
      const body = dialog.locator('.modal-body')
      const sections = body.locator('.catalog-editor-section')
      await expect(sections).toHaveCount(4)
      expect(await sections.evaluateAll((elements) => {
        const boxes = elements.map((el) => el.getBoundingClientRect())
        return boxes.slice(1).every((box, i) => box.top >= boxes[i].bottom)
      })).toBe(true)
      expect(await body.evaluate((el) => el.scrollWidth <= el.clientWidth)).toBe(true)
      if (locale === 'zh-CN') {
        await page.screenshot({ path: `../../reports/r130-editors/product-agent-${width}.png` })
      }
    })
  }
}
