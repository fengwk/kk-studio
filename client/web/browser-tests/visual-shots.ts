import fs from 'node:fs'
import path from 'node:path'
import type { Locator, Page, TestInfo } from '@playwright/test'

/**
 * 共享 UI 视觉回归的截图开关：只有显式设置 `KK_SHARED_UI_SHOTS_DIR` 才落盘，
 * 默认只跑几何/样式断言，不在仓库内产生截图。
 */
const shotsDir = process.env.KK_SHARED_UI_SHOTS_DIR

/** 按指定目录保存截图；目录未配置时什么也不做。 */
export async function shoot(
  page: Page,
  testInfo: TestInfo,
  name: string,
): Promise<void> {
  if (!shotsDir) {
    return
  }
  const file = path.join(shotsDir, `${name}.png`)
  fs.mkdirSync(path.dirname(file), { recursive: true })
  await page.screenshot({ path: file })
  await testInfo.attach(name, { path: file, contentType: 'image/png' })
}

export interface SpacingMetrics {
  /** 计算样式的列间距；normal 记为 0。 */
  columnGap: number
  /** 同一行相邻可见动作之间的最小水平间距；不足两个动作时为 NaN。 */
  minHorizontalGap: number
}

/** 读取弹窗底栏这类横向动作区的真实间距：既看声明间距，也看相邻按钮的实际几何。 */
export function spacingMetrics(locator: Locator): Promise<SpacingMetrics> {
  return locator.evaluate((root) => {
    const style = getComputedStyle(root)
    const readGap = (value: string) => (value === 'normal' ? 0 : Number.parseFloat(value))
    const rects = Array.from(root.querySelectorAll('button, a'))
      .map((element) => element.getBoundingClientRect())
      .filter((rect) => rect.width > 0 && rect.height > 0)
      .sort((left, right) => left.left - right.left)
    let minHorizontalGap = Number.NaN
    if (rects.length > 1) {
      for (let index = 1; index < rects.length; index += 1) {
        for (const other of rects.slice(0, index)) {
          const current = rects[index]
          if (current.top >= other.bottom || other.top >= current.bottom) continue
          const gap = current.left - other.right
          minHorizontalGap = Number.isNaN(minHorizontalGap) ? gap : Math.min(minHorizontalGap, gap)
        }
      }
    }
    return {
      columnGap: readGap(style.columnGap),
      minHorizontalGap,
    }
  })
}

/**
 * 每个单词实际占用的行内矩形数量：>1 说明该单词被拆到了多行（按字符断词）。
 * 中文标签没有空格，整段文本视为一个单词。
 */
export function wordRectCounts(locator: Locator): Promise<number[]> {
  return locator.evaluate((element) => {
    const node = element.firstChild
    if (node === null || node.nodeType !== Node.TEXT_NODE) {
      return []
    }
    const text = node.textContent ?? ''
    const words = [...text.matchAll(/\S+/g)]
    return words.map((match) => {
      const start = match.index ?? 0
      const range = document.createRange()
      range.setStart(node, start)
      range.setEnd(node, start + match[0].length)
      return range.getClientRects().length
    })
  })
}
