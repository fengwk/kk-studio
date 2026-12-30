import { test, expect, type Page } from './fixture'
import './composer-controls-cases'

/**
 * ComposerEditor / ThreadComposer 真实 contenteditable 回归。
 *
 * 运行（在 `client/web/`）：
 *   npm run build:browser
 *   npx playwright test --project composer-editor
 *
 * 覆盖 jsdom 无法真实复现的部分：contenteditable 光标/换行、Chromium IME 组合、
 * 真实文件选择产生的 pill 与整颗删除、上传失败与组合态并发的回滚时序、
 * 隐藏根（active=false）不抢焦点。
 */

async function partsSnapshot(page: Page): Promise<Array<Record<string, string>>> {
  const raw = await page.locator('#parts-json').textContent()
  return JSON.parse(raw ?? '[]') as Array<Record<string, string>>
}

async function partsText(page: Page): Promise<string> {
  return (await partsSnapshot(page))
    .map((part) => (part.type === 'text' ? part.text : `[${part.type}]`))
    .join('')
}

/** 编辑器可见文本：去掉 caret slot 的零宽占位，只保留真实正文。 */
function visibleText(text: string | null): string {
  return (text ?? '').replace(/\u200B/g, '')
}

/** 1x1 PNG fixture for composer attachment regression cases. */
const TINY_PNG = Buffer.from(
  'iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mNk+M9QDwADhgGAWjR9awAAAABJRU5ErkJggg==',
  'base64',
)

async function openHarness(page: Page) {
  // 图片数量预算来自系统窄端点；基座不连后端，先给出可读的默认值。
  await page.route('**/api/platform/settings/image-input*', (route) => route.fulfill({
    status: 200,
    contentType: 'application/json',
    body: JSON.stringify({ maxImagesPerRequest: 20 }),
  }))
  await page.goto('/browser-tests/composer-editor-harness.html')
  await expect(page.locator('[data-testid="root-pane"] .composer-editor')).toBeVisible()
  await expect(page.locator('#submit-count')).toHaveText('0')
}

test.describe('ComposerEditor real contenteditable regression', () => {
  test.beforeEach(async ({ page }) => {
    await openHarness(page)
  })

  test('uploads original JPEG bytes without browser resizing', async ({ page }) => {
    const jpegDataUrl = await page.evaluate(async () => {
      const canvas = document.createElement('canvas')
      canvas.width = 2000
      canvas.height = 1000
      const context = canvas.getContext('2d')!
      context.fillStyle = '#315b7d'
      context.fillRect(0, 0, canvas.width, canvas.height)
      const blob = await new Promise<Blob>((resolve) => canvas.toBlob((value) => resolve(value!), 'image/jpeg', 0.95))
      const jpeg = new Uint8Array(await blob.arrayBuffer())
      const exif = new Uint8Array([
        0xff, 0xe1, 0x00, 0x22,
        0x45, 0x78, 0x69, 0x66, 0, 0,
        0x49, 0x49, 0x2a, 0, 8, 0, 0, 0,
        1, 0, 0x12, 0x01, 3, 0, 1, 0, 0, 0, 6, 0, 0, 0,
        0, 0, 0, 0,
      ])
      const orientedJpeg = new Uint8Array(jpeg.length + exif.length)
      orientedJpeg.set(jpeg.subarray(0, 2))
      orientedJpeg.set(exif, 2)
      orientedJpeg.set(jpeg.subarray(2), 2 + exif.length)
      return Array.from(orientedJpeg)
    })
    await page.locator('input[type="file"]').setInputFiles({
      name: 'large.jpg',
      mimeType: 'image/jpeg',
      buffer: Buffer.from(jpegDataUrl),
    })
    await expect.poll(() => page.evaluate(() => window.imageUploadTestResult.uploaded != null)).toBe(true)
    const result = await page.evaluate(async () => {
      const uploaded = window.imageUploadTestResult.uploaded!
      const bitmap = await createImageBitmap(uploaded)
      const dimensions = { width: bitmap.width, height: bitmap.height }
      bitmap.close()
      return {
        dimensions,
        mediaType: uploaded.type,
        bytes: Array.from(new Uint8Array(await uploaded.arrayBuffer())),
      }
    })
    expect(result.dimensions).toEqual({ width: 1000, height: 2000 })
    expect(result.mediaType).toBe('image/jpeg')
    expect(result.bytes).toEqual(jpegDataUrl)
  })

  test('真实输入回流 ordered parts，Enter 提交一次并清空草稿', async ({ page }) => {
    const editor = page.locator('.composer-editor')
    await editor.click()
    await page.keyboard.type('hello world')

    await expect.poll(() => partsText(page)).toBe('hello world')

    await page.keyboard.press('Enter')
    await expect(page.locator('#submit-count')).toHaveText('1')
    await expect.poll(() => partsText(page)).toBe('')
  })

  test('Shift+Enter 换行归一化为纯文本，不残留块元素', async ({ page }) => {
    const editor = page.locator('.composer-editor')
    await editor.click()
    await page.keyboard.type('line1')
    await page.keyboard.press('Shift+Enter')
    await page.keyboard.type('line2')

    await expect.poll(() => partsText(page)).toBe('line1\nline2')
    expect(await editor.textContent()).toBe('line1\nline2')
    // 规范化后 DOM 只有文本节点，不保留浏览器默认的 div/br 结构。
    expect(await editor.locator('div, br, p').count()).toBe(0)
    await expect(page.locator('#submit-count')).toHaveText('0')
  })

  test('IME 组合期间不回流草稿，组合中 Enter 不提交，候选确认后一次性上屏', async ({ page }) => {
    const editor = page.locator('.composer-editor')
    const client = await page.context().newCDPSession(page)
    await editor.click()

    // 真实 Chromium 组合态：拼音未确认时不产生草稿。
    await client.send('Input.imeSetComposition', {
      text: 'ceshi',
      selectionStart: 5,
      selectionEnd: 5,
    })
    await expect(editor).toHaveText('ceshi')
    await expect.poll(() => partsText(page)).toBe('')

    // 组合中的 Enter 由 IME 确认候选，不得提交消息。
    await editor.evaluate((element) => {
      element.dispatchEvent(
        new KeyboardEvent('keydown', {
          key: 'Enter',
          isComposing: true,
          bubbles: true,
          cancelable: true,
        }),
      )
    })
    await expect(page.locator('#submit-count')).toHaveText('0')

    // 上屏：组合结束，汉字完整保留且只出现一次。
    await client.send('Input.insertText', { text: '测试' })
    await expect.poll(() => partsText(page)).toBe('测试')
    expect(visibleText(await editor.textContent())).toBe('测试')

    // 组合结束后的 Enter 正常提交。
    await page.keyboard.press('Enter')
    await expect(page.locator('#submit-count')).toHaveText('1')
    expect(await page.locator('#last-submitted').textContent()).toContain('测试')
  })

  test('pill 相邻边界可连续 IME 组合，slot 不污染草稿与可见文本', async ({ page }) => {
    // 事故根因：不可编辑 pill 之后缺少可编辑文本位置，首个键之后组合态进入 pill 而卡住。
    // 本用例验证 pill 之后的 caret slot 能承载完整的多次组合，且不进入 parts 与正文。
    const editor = page.locator('.composer-editor')
    const client = await page.context().newCDPSession(page)
    await editor.click()
    await page.keyboard.type('原文')

    await page.setInputFiles('input[type="file"]', {
      name: 'shot.png',
      mimeType: 'image/png',
      buffer: TINY_PNG,
    })
    await expect(page.locator('.composer-pill')).toHaveCount(1)
    await expect.poll(() => partsText(page)).toBe('原文[attachment]')

    // 光标自动落在 pill 之后的 caret slot 内，且该位置确实是可编辑文本节点。
    const caretInSlot = await page.evaluate(() => {
      const selection = window.getSelection()
      if (!selection || selection.rangeCount === 0) {
        return false
      }
      const range = selection.getRangeAt(0)
      const element = range.startContainer.parentElement
      return Boolean(range.collapsed && element?.hasAttribute('data-caret-slot'))
    })
    expect(caretInSlot).toBe(true)

    // 连续两次组合：每次都必须完整上屏（首个键之后不得卡住）。
    await client.send('Input.imeSetComposition', {
      text: 'zhong',
      selectionStart: 5,
      selectionEnd: 5,
    })
    await client.send('Input.insertText', { text: '中' })
    await expect.poll(() => partsText(page)).toBe('原文[attachment]中')

    await client.send('Input.imeSetComposition', {
      text: 'wen',
      selectionStart: 3,
      selectionEnd: 3,
    })
    await client.send('Input.insertText', { text: '文' })
    await expect.poll(() => partsText(page)).toBe('原文[attachment]中文')

    // slot 去掉哨兵后与真实输入完全一致，没有不可见字符污染。
    expect(visibleText(await editor.textContent())).toBe('原文[shot.png]中文')
    expect(await page.locator('#parts-json').textContent()).not.toContain('\u200B')
  })

  test('文件选择插入 pill，光标就位后 Backspace 整颗删除', async ({ page }) => {
    const editor = page.locator('.composer-editor')
    await editor.click()
    await page.keyboard.type('ab')

    await page.setInputFiles('input[type="file"]', {
      name: 'shot.png',
      mimeType: 'image/png',
      buffer: TINY_PNG,
    })
    await expect(page.locator('.composer-pill')).toHaveCount(1)
    await expect(page.locator('.composer-pill')).toHaveText('[shot.png]')
    await expect.poll(() => partsText(page)).toBe('ab[attachment]')

    // 光标落在 pill 之后：Backspace 删除整颗 pill 并回流草稿。
    await page.keyboard.press('End')
    await page.keyboard.press('Backspace')
    await expect(page.locator('.composer-pill')).toHaveCount(0)
    await expect.poll(() => partsText(page)).toBe('ab')

    // pill 删除后仍可继续输入，光标与草稿保持一致。
    await page.keyboard.type(' tail')
    await expect.poll(() => partsText(page)).toBe('ab tail')
  })

  test('临时附件上传失败与 IME 组合并发时保留组合态，组合结束后可重试成功', async ({ page }) => {
    const editor = page.locator('.composer-editor')
    await editor.click()
    await page.click('#fail-upload-btn')

    await page.setInputFiles('input[type="file"]', {
      name: 'failing.bin',
      mimeType: 'application/octet-stream',
      buffer: Buffer.from([1]),
    })
    await expect(page.locator('.composer-pill')).toHaveCount(1)

    const item = page.locator('[role="listitem"][data-filename="failing.bin"]')
    const client = await page.context().newCDPSession(page)
    try {
      await client.send('Input.imeSetComposition', {
        text: 'ceshi',
        selectionStart: 5,
        selectionEnd: 5,
      })
      await expect(editor).toContainText('ceshi')
      await expect(editor).toHaveAttribute('data-composing', 'true')
      await expect(item).toHaveClass(/is-uploading/)
      await page.evaluate(() => window.dispatchEvent(new Event('release-upload-failure')))
      await expect(item).toHaveClass(/is-failed/)
      await expect(editor).toHaveAttribute('data-composing', 'true')
      await expect(editor).toContainText('ceshi')
      await expect(page.locator('.composer-pill')).toHaveCount(1)
      await client.send('Input.insertText', { text: '测试' })
    } finally {
      await client.detach()
    }
    await expect.poll(() => partsText(page)).toBe('[attachment]测试')
    expect(visibleText(await editor.textContent())).toBe('[failing.bin]测试')

    await item.getByRole('button', { name: '重试上传 failing.bin' }).click()
    await expect(item).toHaveClass(/is-ready/)
  })

  test('选区删除跨 pill 后仍保留可编辑边界，可继续输入并提交', async ({ page }) => {
    const editor = page.locator('.composer-editor')
    const client = await page.context().newCDPSession(page)
    await editor.click()
    await page.keyboard.type('keep ')

    await page.setInputFiles('input[type="file"]', {
      name: 'del.txt',
      mimeType: 'text/plain',
      buffer: Buffer.from('x'),
    })
    await expect(page.locator('.composer-pill')).toHaveCount(1)
    await expect.poll(() => partsText(page)).toBe('keep [attachment]')

    // 选中「空格 + pill + 其后边界」并按 Backspace：整段语义删除，pill 与占位一起消失。
    await page.evaluate(() => {
      const editorEl = document.querySelector('.composer-editor') as HTMLElement
      const pill = editorEl.querySelector('.composer-pill') as HTMLElement
      const lead = editorEl.firstChild as Text
      const range = document.createRange()
      range.setStart(lead, (lead.textContent ?? '').length - 1)
      range.setEndAfter(pill)
      const selection = window.getSelection()
      selection?.removeAllRanges()
      selection?.addRange(range)
    })
    await page.keyboard.press('Backspace')
    await expect(page.locator('.composer-pill')).toHaveCount(0)
    await expect.poll(() => partsText(page)).toBe('keep')

    // 删除后光标仍在可编辑文本里：中文组合照常上屏，正文无哨兵字符。
    await client.send('Input.imeSetComposition', {
      text: 'hou',
      selectionStart: 3,
      selectionEnd: 3,
    })
    await client.send('Input.insertText', { text: '后' })
    await expect.poll(() => partsText(page)).toBe('keep后')
    expect(visibleText(await editor.textContent())).toBe('keep后')
  })

  test('active=false 的隐藏根不响应全局 Escape、不抢焦点，恢复可见后回到编辑器', async ({ page }) => {
    const editor = page.locator('.composer-editor')
    await expect(editor).toBeVisible()

    await page.uncheck('#active-toggle')
    await expect(page.locator('.thread-composer')).toHaveAttribute('hidden', '')

    await page.click('#outside-btn')
    await expect(page.locator('#outside-btn')).toBeFocused()
    await page.keyboard.press('Escape')
    await expect(editor).not.toBeFocused()

    // 恢复可见：既有 active 语义仍然把焦点恢复到编辑器末尾。
    await page.check('#active-toggle')
    await expect(editor).toBeFocused()
  })

  test('禁用后键盘剪切不移除选中的正文与附件', async ({ page }) => {
    const editor = page.locator('.composer-editor')
    await editor.fill('locked')
    await page.setInputFiles('input[type="file"]', {
      name: 'locked.txt', mimeType: 'text/plain', buffer: Buffer.from('x'),
    })
    await expect.poll(() => partsText(page)).toBe('locked[attachment]')
    await page.check('#disabled-toggle')
    await expect(editor).toHaveAttribute('contenteditable', 'false')
    const selected = await editor.evaluate((element) => {
      const selection = window.getSelection()!
      selection.selectAllChildren(element)
      return selection.getRangeAt(0).toString()
    })
    expect(visibleText(selected)).toBe('locked[locked.txt]')
    expect(selected).toContain('\u200B')
    await page.keyboard.press('Control+x')
    expect(await editor.textContent()).toBe(selected)
    expect(await partsText(page)).toBe('locked[attachment]')
  })

  test('禁用草稿时 paste/drop/Enter 不编排附件、不提交、不改草稿', async ({ page }) => {
    const editor = page.locator('.composer-editor')
    await editor.click()
    await page.keyboard.type('锁定草稿')

    await page.click('#disabled-toggle')
    await expect(editor).toHaveAttribute('contenteditable', 'false')

    // 真实浏览器里 contentEditable=false 仍会收到 drop/paste：不得产生 pill、不得改写草稿，
    // 也不得 preventDefault 伪装成已处理。
    const prevented = await page.evaluate(() => {
      const target = document.querySelector('.composer-editor') as HTMLElement
      const makeTransfer = (name: string) => {
        const transfer = new DataTransfer()
        transfer.items.add(new File([new Uint8Array([1])], name, { type: 'image/png' }))
        transfer.setData('text/plain', '粘贴文本')
        return transfer
      }
      const dropPrevented = !target.dispatchEvent(
        new DragEvent('drop', {
          bubbles: true,
          cancelable: true,
          dataTransfer: makeTransfer('dropped.png'),
        }),
      )
      const pastePrevented = !target.dispatchEvent(
        new ClipboardEvent('paste', {
          bubbles: true,
          cancelable: true,
          clipboardData: makeTransfer('pasted.png'),
        }),
      )
      return { dropPrevented, pastePrevented }
    })
    expect(prevented).toEqual({ dropPrevented: false, pastePrevented: false })

    await page.keyboard.press('Enter')

    await expect(page.locator('.composer-pill')).toHaveCount(0)
    await expect(page.locator('#submit-count')).toHaveText('0')
    await expect.poll(() => partsText(page)).toBe('锁定草稿')
  })

  test('active=false 切换时已开始的 IME 组合不丢文本、不报错、不提交', async ({ page }) => {
    const editor = page.locator('.composer-editor')
    const client = await page.context().newCDPSession(page)
    await editor.click()

    // 组合进行中（拼音未确认，尚未进入草稿）。
    await client.send('Input.imeSetComposition', {
      text: 'ceshi',
      selectionStart: 5,
      selectionEnd: 5,
    })
    await expect(editor).toContainText('ceshi')
    await expect.poll(() => partsText(page)).toBe('')

    // 根被隐藏：contenteditable 失去可见性/焦点时组合必须被完整结算，
    // 既不抛错、不提交，也不丢字或留下半成品 DOM。
    await page.uncheck('#active-toggle')
    await expect(page.locator('.thread-composer')).toHaveAttribute('hidden', '')
    await expect.poll(() => partsText(page)).toBe('ceshi')
    await expect(page.locator('#submit-count')).toHaveText('0')

    // 恢复可见后草稿与组合文本一致，可继续作为正常草稿提交。
    await page.check('#active-toggle')
    await expect(editor).toBeFocused()
    expect(await editor.textContent()).toBe('ceshi')
    await expect.poll(() => partsText(page)).toBe('ceshi')
    await page.keyboard.press('Enter')
    await expect(page.locator('#submit-count')).toHaveText('1')
    expect(await page.locator('#last-submitted').textContent()).toContain('ceshi')
  })
})
