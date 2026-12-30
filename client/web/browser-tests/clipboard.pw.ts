import { expect, test } from '@playwright/test'
import { copyTextToClipboard } from '../src/shared/lib/clipboard'

for (const success of [true, false]) {
  test(`clipboard fallback preserves focus and selection (success=${success})`, async ({ page }) => {
    await page.setContent('<p>selected text</p><button>Copy</button><input value="abcdef">')
    await page.evaluate((success) => {
      Object.defineProperty(navigator, 'clipboard', { value: undefined })
      document.execCommand = (command) => {
        const area = document.activeElement
        if (command === 'copy' && area instanceof HTMLTextAreaElement && area.value === 'sample') {
          document.body.dataset.copied = String(Number(document.body.dataset.copied ?? 0) + 1)
        }
        return success
      }
      document.querySelector('button')!.focus()
      const text = document.querySelector('p')!.firstChild!
      window.getSelection()!.setBaseAndExtent(text, 8, text, 0)
    }, success)
    expect(await page.evaluate(copyTextToClipboard, 'sample')).toBe(success)
    expect(await page.locator('body').getAttribute('data-copied')).toBe('1')
    expect(await page.evaluate(() => [document.activeElement?.tagName, window.getSelection()?.toString(), window.getSelection()?.anchorOffset])).toEqual(['BUTTON', 'selected', 8])
    const input = page.locator('input')
    await input.evaluate((field: HTMLInputElement) => {
      field.focus()
      field.setSelectionRange(1, 4, 'backward')
    })
    expect(await page.evaluate(copyTextToClipboard, 'sample')).toBe(success)
    expect(await input.evaluate((field: HTMLInputElement) => [document.activeElement === field, field.selectionStart, field.selectionEnd, field.selectionDirection])).toEqual([true, 1, 4, 'backward'])
    expect(await page.locator('body').getAttribute('data-copied')).toBe('2')
    await expect(page.locator('textarea')).toHaveCount(0)
  })
}
