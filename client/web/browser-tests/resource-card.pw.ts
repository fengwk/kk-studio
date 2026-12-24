import { expect, test, tokenColor, type Locator, type Page } from './fixture'

/**
 * 共享资源卡的真实浏览器几何/键盘/状态回归：
 * 这些断言必须测计算样式与实际布局盒，不能只用 jsdom 的 class 字符串代替。
 */

const HARNESS_URL = '/browser-tests/resource-card-harness.html'

function standardCard(page: Page): Locator {
  return page.locator('.resource-card.harness-standard')
}

/** 计算样式/几何一次性取回，避免多次 evaluate 之间的不一致。 */
async function cardMetrics(card: Locator) {
  return card.evaluate((element) => {
    const cardStyle = getComputedStyle(element)
    const icon = element.querySelector('.resource-card-icon') as HTMLElement
    const title = element.querySelector('.resource-card-title') as HTMLElement
    const subtitle = element.querySelector('.resource-card-subtitle') as HTMLElement
    const label = element.querySelector('.resource-card-meta-label') as HTMLElement
    const value = element.querySelector('.resource-card-meta-value') as HTMLElement
    const action = element.querySelector('.resource-card-actions button') as HTMLElement
    const actionStyle = getComputedStyle(action)
    const iconStyle = getComputedStyle(icon)
    const titleStyle = getComputedStyle(title)
    const actionRect = action.getBoundingClientRect()
    return {
      padding: cardStyle.padding,
      borderRadius: cardStyle.borderRadius,
      cardMinHeight: cardStyle.minHeight,
      iconWidth: iconStyle.width,
      iconHeight: iconStyle.height,
      iconRadius: iconStyle.borderRadius,
      titleFontSize: titleStyle.fontSize,
      titleFontWeight: titleStyle.fontWeight,
      subtitleFontSize: getComputedStyle(subtitle).fontSize,
      labelFontSize: getComputedStyle(label).fontSize,
      valueFontSize: getComputedStyle(value).fontSize,
      actionHeight: actionRect.height,
      actionFontSize: actionStyle.fontSize,
    }
  })
}

test.describe('Shared resource card foundation', () => {
  test('keeps the compact shared card metrics, action size and 16px grid gap', async ({ page }) => {
    await page.setViewportSize({ width: 1200, height: 900 })
    await page.goto(HARNESS_URL)

    const card = standardCard(page)
    await expect(card).toBeVisible()
    const metrics = await cardMetrics(card)

    expect(metrics.padding).toBe('16px')
    expect(metrics.borderRadius).toBe('8px')
    expect(metrics.iconWidth).toBe('40px')
    expect(metrics.iconHeight).toBe('40px')
    expect(metrics.iconRadius).toBe('8px')
    expect(metrics.titleFontSize).toBe('15px')
    expect(metrics.titleFontWeight).toBe('600')
    expect(metrics.subtitleFontSize).toBe('12px')
    expect(metrics.labelFontSize).toBe('13px')
    expect(metrics.valueFontSize).toBe('13px')
    // 紧凑动作 = 28px（普通控件 32px 的紧凑档）。
    expect(metrics.actionHeight).toBe(28)
    expect(metrics.actionFontSize).toBe('12px')
    // 卡片不带固定 min-height。
    expect(metrics.cardMinHeight).toBe('auto')

    const gridGap = await page
      .locator('.resource-grid')
      .first()
      .evaluate((element) => getComputedStyle(element).gap)
    expect(gridGap).toBe('16px')

    // 1200px 宽度下栅格自适应为多列。
    const xs = await page
      .locator('.resource-grid')
      .first()
      .locator('> *')
      .evaluateAll((items) => items.map((item) => Math.round(item.getBoundingClientRect().x)))
    expect(new Set(xs).size).toBeGreaterThanOrEqual(2)
  })

  test('keeps the head badge right-aligned inside the title row', async ({ page }) => {
    await page.setViewportSize({ width: 1200, height: 900 })
    await page.goto(HARNESS_URL)

    const head = standardCard(page).locator('.resource-card-head')
    const badge = page.locator('#standard-badge')
    await expect(badge).toBeVisible()
    const headBox = (await head.boundingBox())!
    const badgeBox = (await badge.boundingBox())!

    // 标记落在标题行右端，且不越出卡片内边距。
    expect(badgeBox.x).toBeGreaterThan(headBox.x + headBox.width / 2)
    expect(badgeBox.x + badgeBox.width).toBeLessThanOrEqual(headBox.x + headBox.width + 0.5)
  })

  test('grows with content instead of reserving a fixed card height', async ({ page }) => {
    await page.setViewportSize({ width: 1200, height: 900 })
    await page.goto(HARNESS_URL)

    const minimal = page.locator('.resource-card.harness-minimal')
    const long = page.locator('.resource-card.harness-long')
    const minimalHeight = (await minimal.boundingBox())!.height
    const longHeight = (await long.boundingBox())!.height

    // 共享卡按内容生长，不预留固定卡高。
    expect(minimalHeight).toBeLessThan(150)
    expect(longHeight).toBeGreaterThan(minimalHeight)
  })

  test('truncates a long title while keeping the full name, and wraps long values without overflow', async ({
    page,
  }) => {
    await page.setViewportSize({ width: 360, height: 900 })
    await page.goto(HARNESS_URL)

    const long = page.locator('.resource-card.harness-long')
    const title = long.locator('.resource-card-title')
    const titleMetrics = await title.evaluate((element) => ({
      full: element.getAttribute('title'),
      scrollWidth: element.scrollWidth,
      clientWidth: element.clientWidth,
      ellipsis: getComputedStyle(element).textOverflow,
    }))
    expect(titleMetrics.full).toBe(
      'a-very-long-resource-name-that-must-be-truncated-with-the-full-name-kept-available',
    )
    expect(titleMetrics.ellipsis).toBe('ellipsis')
    expect(titleMetrics.scrollWidth).toBeGreaterThan(titleMetrics.clientWidth)

    // 换行值必须留在卡内，不能横向溢出。
    const card = (await long.boundingBox())!
    const wrappedValue = long.locator('.resource-card-meta-value.is-wrap')
    const wrappedBox = (await wrappedValue.boundingBox())!
    expect(wrappedBox.x + wrappedBox.width).toBeLessThanOrEqual(card.x + card.width - 16 + 0.5)
    expect(await wrappedValue.evaluate((element) => getComputedStyle(element).whiteSpace)).toBe(
      'normal',
    )

    // 空值行保留占位高度且不显示伪占位符。
    const emptyValue = long.locator('.resource-card-meta-value.is-empty')
    expect(await emptyValue.evaluate((element) => element.textContent)).toBe('')
    expect((await emptyValue.boundingBox())!.height).toBeGreaterThan(0)
  })

  test('stays a single column without horizontal overflow on a narrow viewport', async ({ page }) => {
    await page.setViewportSize({ width: 360, height: 900 })
    await page.goto(HARNESS_URL)

    const overflow = await page.evaluate(() => ({
      scrollWidth: document.documentElement.scrollWidth,
      clientWidth: document.documentElement.clientWidth,
    }))
    expect(overflow.scrollWidth).toBeLessThanOrEqual(overflow.clientWidth + 1)

    const xs = await page
      .locator('.resource-grid')
      .first()
      .locator('> *')
      .evaluateAll((items) => items.map((item) => Math.round(item.getBoundingClientRect().x)))
    expect(new Set(xs).size).toBe(1)
  })

  test('keeps keyboard focus ring, danger and disabled states on card actions', async ({ page }) => {
    await page.setViewportSize({ width: 1200, height: 900 })
    await page.goto(HARNESS_URL)

    // 键盘导航到卡片动作：必须出现可见焦点环。
    const target = page.locator('#card-focus-target')
    for (let i = 0; i < 12; i += 1) {
      await page.keyboard.press('Tab')
      const focusedId = await page.evaluate(() => document.activeElement?.id ?? '')
      if (focusedId === 'card-focus-target') {
        break
      }
    }
    await expect(target).toBeFocused()
    await expect(target).toHaveCSS('outline-width', '1px')
    await expect(target).toHaveCSS('outline-color', await tokenColor(page, '--focus'))

    // 禁用动作：不可点击、视觉降透明度并显示禁用光标。
    const disabled = page.locator('#card-disabled-action')
    await expect(disabled).toBeDisabled()
    const disabledStyle = await disabled.evaluate((element) => ({
      opacity: getComputedStyle(element).opacity,
      cursor: getComputedStyle(element).cursor,
      color: getComputedStyle(element).color,
    }))
    expect(disabledStyle.cursor).toBe('not-allowed')
    expect(Number(disabledStyle.opacity)).toBeLessThan(1)

    // danger 语义必须落到主题 danger token，而不是临时硬编码色。
    const dangerToken = await page.evaluate(() =>
      getComputedStyle(document.documentElement).getPropertyValue('--danger').trim(),
    )
    const dangerProbe = await page.evaluate((token) => {
      const probe = document.createElement('span')
      probe.style.color = token
      document.body.append(probe)
      const applied = getComputedStyle(probe).color
      probe.remove()
      return applied
    }, dangerToken)
    expect(disabledStyle.color).toBe(dangerProbe)
  })
})

const PANELS_HARNESS_URL = '/browser-tests/resource-card-harness.html?panels=1'

test.describe('Resource panels and their create actions', () => {
  test('gives empty catalogs one compact create action and a descriptive heading', async ({ page }) => {
    await page.setViewportSize({ width: 1280, height: 900 })
    await page.goto(PANELS_HARNESS_URL)
    for (const id of ['models', 'providers']) {
      const empty = page.locator(`#section-${id}-empty .resource-empty-state`)
      await expect(empty.getByRole('heading')).toBeVisible()
      const action = empty.getByRole('button')
      await expect(action).toHaveCount(1)
      expect((await action.boundingBox())!.height).toBeLessThan(64)
    }
  })

  // 1280px 宽屏：同行卡片自然等高 (grid stretch)，内容丰富时卡片高度自然增长
  test('stretches to same height in same row and grows naturally with content on 1280px desktop', async ({
    page,
  }, testInfo) => {
    await page.setViewportSize({ width: 1280, height: 900 })
    await page.goto(PANELS_HARNESS_URL)

    const section = page.locator('#section-models-populated')
    const cards = section.locator('.resource-grid > .resource-card')
    const action = section.getByRole('button', { name: '新建模型' })
    await expect(cards).toHaveCount(3)
    const create = (await action.boundingBox())!
    const [first, second] = await Promise.all([cards.nth(0).boundingBox(), cards.nth(1).boundingBox()])
    expect(create.y + create.height).toBeLessThanOrEqual(first!.y)
    expect(first!.y).toBe(second!.y)
    expect(Math.abs(first!.height - second!.height)).toBeLessThanOrEqual(1)
    await page.screenshot({ path: testInfo.outputPath('desktop-populated-cards.png') })
  })

  // Three resources in two columns exercise equal heights across two rows.
  test('equalizes cross-row card heights and aligns actions within each multi-row grid on desktop', async ({
    page,
  }, testInfo) => {
    await page.setViewportSize({ width: 1080, height: 900 })
    await page.goto(PANELS_HARNESS_URL)

    const sections = [
      '#section-models-populated',
      '#section-providers-populated',
      '#section-agents-populated',
      '#section-environments-populated',
      '#section-varying-intros',
    ]

    for (const selector of sections) {
      const section = page.locator(selector)
      const gridItems = await section.locator('.resource-grid > *').evaluateAll((items) =>
        items.map((item) => {
          const rect = item.getBoundingClientRect()
          const actions = item.querySelector('.resource-card-actions') as HTMLElement | null
          const actionsRect = actions?.getBoundingClientRect() ?? null
          return {
            x: Math.round(rect.x),
            y: Math.round(rect.y),
            height: rect.height,
            bottomInset: actionsRect ? rect.bottom - actionsRect.bottom : null,
            scrollHeight: item.scrollHeight,
            clientHeight: item.clientHeight,
          }
        }),
      )

      expect(gridItems.length, `${selector}: resource count`).toBeGreaterThanOrEqual(3)
      expect(new Set(gridItems.map((item) => item.x)).size, `${selector}: multi-column`).toBeGreaterThanOrEqual(2)
      expect(new Set(gridItems.map((item) => item.y)).size, `${selector}: multi-row`).toBeGreaterThanOrEqual(2)

      const heights = gridItems.map((item) => item.height)
      expect(
        Math.max(...heights) - Math.min(...heights),
        `${selector}: cross-row heights must match`,
      ).toBeLessThanOrEqual(1.5)

      for (const item of gridItems) {
        expect(item.scrollHeight, `${selector}: no vertical clipping`).toBeLessThanOrEqual(item.clientHeight + 1)
        if (item.bottomInset !== null) {
          // 16px card bottom padding aligns action containers across all cards.
          expect(Math.abs(item.bottomInset - 16), `${selector}: action area bottom alignment`).toBeLessThanOrEqual(1.5)
        }
      }
    }

    // 合成不同介绍长度列表按最长卡自然撑高，不锁死固定高度。
    const introHeight = (await page.locator('#section-varying-intros .intro-card-short').boundingBox())!.height
    expect(introHeight).toBeGreaterThan(220)

    await page.locator('#section-models-populated').screenshot({
      path: testInfo.outputPath('desktop-models-cross-row.png'),
    })
    await page.locator('#section-varying-intros').screenshot({
      path: testInfo.outputPath('desktop-cross-row-equal-heights.png'),
    })
  })

  // 390px 移动单列：恢复自然排布高度，长介绍与元信息完整展示不被截断
  test('keeps natural heights without clipping long introductions on 390px mobile', async ({
    page,
  }, testInfo) => {
    await page.setViewportSize({ width: 390, height: 844 })
    await page.goto(PANELS_HARNESS_URL)

    const overflow = await page.evaluate(() => ({
      scrollWidth: document.documentElement.scrollWidth,
      clientWidth: document.documentElement.clientWidth,
    }))
    expect(overflow.scrollWidth).toBeLessThanOrEqual(overflow.clientWidth + 1)

    // 合成不同介绍长度卡片在单列下保持自然高度差异，且无垂直/水平截断。
    const introShort = page.locator('#section-varying-intros .intro-card-short')
    const introLong = page.locator('#section-varying-intros .intro-card-long')
    const shortHeight = (await introShort.boundingBox())!.height
    const longHeight = (await introLong.boundingBox())!.height
    expect(longHeight).toBeGreaterThan(shortHeight + 30)

    const introMetrics = await page.locator('#section-varying-intros .resource-card').evaluateAll((cards) =>
      cards.map((card) => {
        const content = card.querySelector('.resource-card-content') as HTMLElement
        const actions = card.querySelector('.resource-card-actions') as HTMLElement
        const cardRect = card.getBoundingClientRect()
        const contentRect = content.getBoundingClientRect()
        const actionsRect = actions.getBoundingClientRect()
        return {
          cardScrollOverflowY: card.scrollHeight - card.clientHeight,
          cardScrollOverflowX: card.scrollWidth - card.clientWidth,
          contentScrollOverflowY: content.scrollHeight - content.clientHeight,
          contentScrollOverflowX: content.scrollWidth - content.clientWidth,
          contentAboveActions: contentRect.bottom <= actionsRect.top + 1,
          contentInsidePadding: contentRect.right <= cardRect.right - 16 + 1,
        }
      }),
    )
    for (const metric of introMetrics) {
      expect(metric.cardScrollOverflowY).toBeLessThanOrEqual(1)
      expect(metric.cardScrollOverflowX).toBeLessThanOrEqual(1)
      expect(metric.contentScrollOverflowY).toBeLessThanOrEqual(1)
      expect(metric.contentScrollOverflowX).toBeLessThanOrEqual(1)
      expect(metric.contentAboveActions).toBe(true)
      expect(metric.contentInsidePadding).toBe(true)
    }

    // 真实资源列表在移动单列同样保持自然高度（短卡不撑成高卡或 CreateCard 高度）。
    const modelGroupHeight = (await page.locator('#section-models-populated .resource-card').nth(2).boundingBox())!.height
    const modelSingleHeight = (await page.locator('#section-models-populated .resource-card').nth(0).boundingBox())!.height
    expect(modelSingleHeight).toBeGreaterThan(modelGroupHeight + 30)

    const minimalAgentHeight = (await page.locator('#section-agents-populated .resource-card').filter({ hasText: 'quick-assistant' }).boundingBox())!.height
    const fullAgentHeight = (await page.locator('#section-agents-populated .resource-card').filter({ hasText: 'coding-architect' }).boundingBox())!.height
    expect(fullAgentHeight).toBeGreaterThan(minimalAgentHeight + 30)

    const envCreateHeight = (await page.locator('#section-environments-populated .create-card').boundingBox())!.height
    const envCompactHeight = (await page.locator('#section-environments-populated .resource-card').nth(2).boundingBox())!.height
    expect(envCreateHeight).toBeGreaterThan(envCompactHeight + 20)

    await page.locator('#section-varying-intros').screenshot({
      path: testInfo.outputPath('mobile-varying-intros.png'),
    })
  })

  // 390px 窄屏移动视口：单列自适应、无横向溢出，空态保持最小高度
  test('keeps empty-state actions compact and resource cards in one column at 390px', async ({
    page,
  }, testInfo) => {
    await page.setViewportSize({ width: 390, height: 844 })
    await page.goto(PANELS_HARNESS_URL)

    const overflow = await page.evaluate(() => ({
      scrollWidth: document.documentElement.scrollWidth,
      clientWidth: document.documentElement.clientWidth,
    }))
    expect(overflow.scrollWidth).toBeLessThanOrEqual(overflow.clientWidth + 1)

    for (const id of ['models', 'providers']) {
      const area = page.locator(`#section-${id}-empty .resource-empty-state`)
      const button = area.getByRole('button')
      const box = (await button.boundingBox())!
      expect(box.width).toBeLessThanOrEqual((await area.boundingBox())!.width)
      expect(box.height).toBeLessThan(64)
    }
    // 窄屏下每个栅格皆单列排布（每个卡片的 x 相同）
    const modelGridItems = page.locator('#section-models-populated .resource-grid > *')
    const xs = await modelGridItems.evaluateAll((items) =>
      items.map((item) => Math.round(item.getBoundingClientRect().x)),
    )
    expect(new Set(xs).size).toBe(1)

    await page.screenshot({ path: testInfo.outputPath('mobile-panels-layout.png') })
  })

  // The empty-state action and page-header action invoke the same creation flow.
  test('opens creation from the empty state or populated page header', async ({
    page,
  }) => {
    await page.setViewportSize({ width: 1280, height: 900 })
    await page.goto(PANELS_HARNESS_URL)

    const actionLog = page.locator('#action-log')
    await expect(actionLog).toHaveText('idle')

    // 1. 点击模型空态新建卡片
    await page.locator('#section-models-empty .resource-empty-state button').click()
    await expect(actionLog).toHaveText('create-model-empty')

    // 2. 点击供应商空态新建卡片
    await page.locator('#section-providers-empty .resource-empty-state button').click()
    await expect(actionLog).toHaveText('create-provider-empty')

    // 3. 点击有卡片场景下的模型新建卡片
    await page.locator('#section-models-populated .page-heading button').click()
    await expect(actionLog).toHaveText('create-model-populated')

    // 4. 点击有卡片场景下的供应商新建卡片
    await page.locator('#section-providers-populated .page-heading button').click()
    await expect(actionLog).toHaveText('create-provider-populated')
  })
})

const PROVIDER_CARD_URL = '/browser-tests/resource-card-harness.html?provider=1'

/** 供应商卡片文案的截图矩阵：中英双语 × 桌面/窄屏视口。 */
const PROVIDER_CARD_VIEWPORTS = [
  { name: '1440x900', width: 1440, height: 900 },
  { name: '390x844', width: 390, height: 844 },
] as const

const PROVIDER_CARD_LOCALES = [
  { locale: 'zh-CN', baseUrlLabel: '基础 URL' },
  { locale: 'en-US', baseUrlLabel: 'Base URL' },
] as const

test.describe('Provider card base URL label', () => {
  for (const viewport of PROVIDER_CARD_VIEWPORTS) {
    for (const { locale, baseUrlLabel } of PROVIDER_CARD_LOCALES) {
      const suffix = `${viewport.name}-${locale}`

      test(`labels the provider endpoint with the form wording at ${suffix}`, async ({
        page,
      }, testInfo) => {
        await page.setViewportSize({ width: viewport.width, height: viewport.height })
        await page.goto(`${PROVIDER_CARD_URL}&locale=${locale}`)
        const card = page.locator('article.resource-card')
        await expect(card).toBeVisible()

        const endpoint = card.locator('.resource-card-meta-row').filter({ hasText: 'https://api.openai.com/v1' })
        await expect(endpoint.locator('.resource-card-meta-label')).toHaveText(baseUrlLabel)

        // 截图必须能证明整张卡片可见：卡片完整落在视口内且无横向溢出。
        const cardBox = (await card.boundingBox())!
        expect(cardBox.x).toBeGreaterThanOrEqual(0)
        expect(cardBox.x + cardBox.width).toBeLessThanOrEqual(viewport.width + 0.5)
        expect(cardBox.y).toBeGreaterThanOrEqual(0)
        expect(cardBox.y + cardBox.height).toBeLessThanOrEqual(viewport.height + 0.5)
        const overflow = await page.evaluate(() => ({
          scrollWidth: document.documentElement.scrollWidth,
          clientWidth: document.documentElement.clientWidth,
        }))
        expect(overflow.scrollWidth).toBeLessThanOrEqual(overflow.clientWidth + 1)

        await page.evaluate(() => document.fonts.ready.then(() => undefined))
        await page.screenshot({ path: testInfo.outputPath(`provider-card-${suffix}.png`) })
      })
    }
  }
})
