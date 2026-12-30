import { expect, test } from './fixture'
import { FIXTURE_MODELS } from './model-browser-fixtures'

test('renders the shared model and grouped capability pickers across their host forms', async ({ page }) => {
  await page.setViewportSize({ width: 1280, height: 900 })
  await page.route('**/api/platform/models', (route) => route.fulfill({ json: FIXTURE_MODELS }))
  await page.goto('/browser-tests/pickers-harness.html')

  await expect(page.getByRole('region', { name: 'Agent configuration fixture' })).toBeVisible()
  await expect(page.getByRole('region', { name: 'Model group edit fixture' })).toBeVisible()
  // Tool candidates are not grouped or filtered by provider; subagent grouping is unchanged.
  await expect(page.getByRole('button', { name: /^Manage / })).toHaveCount(0)
  await expect(page.getByRole('searchbox')).toHaveCount(2)
  await expect(page.getByText('BUILTIN', { exact: true })).toHaveCount(0)
  await expect(page.getByText('APP', { exact: true })).toHaveCount(0)
  await expect(page.getByText('Read workspace files', { exact: true })).toBeVisible()
  await expect(page.getByText('Search workspace file contents', { exact: true })).toBeVisible()
  const grep = page.getByRole('checkbox', { name: 'grep', exact: true })
  await expect(grep).not.toBeChecked()
  await grep.press('Space')
  await expect(grep).toBeChecked()
  await expect(page.getByRole('combobox', { name: 'Skills' })).toHaveCount(0)
  await expect(page.getByRole('checkbox', { name: 'Read', exact: true })).toBeChecked()
  await page.screenshot({ path: test.info().outputPath('pickers-desktop.png'), fullPage: true })

  await page.setViewportSize({ width: 390, height: 844 })
  await expect(page.getByRole('region', { name: 'Agent configuration fixture' })).toBeVisible()
  await expect(page.evaluate(() => document.documentElement.scrollWidth <= document.documentElement.clientWidth)).resolves.toBe(true)
  await page.screenshot({ path: test.info().outputPath('pickers-mobile.png'), fullPage: true })
})
