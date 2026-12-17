import { expect, test } from '@playwright/test'
import {
  testDaemonConfig,
  testEnvironment,
  testRuntimeStatus,
} from '@/test-support/environment-test-fixtures'

const serverConfig = testDaemonConfig({
  lsp: {
    servers: {
      jdtls: {
        command: ['jdtls'],
        extensions: ['.java'],
        enabled: false,
        env: {},
      },
    },
  },
})
const environment = testEnvironment({
  id: 'env-switch-geometry',
  name: 'switch-geometry',
  status: 'OFFLINE',
  ready: false,
  daemonConfig: serverConfig,
})

test('environment server switch keeps aligned desktop and touch geometry', async ({ page }) => {
  await page.emulateMedia({ reducedMotion: 'reduce' })
  await page.route('**/api/platform/environments**', async route => {
    const path = new URL(route.request().url()).pathname
    if (path.endsWith('/runtime')) return route.fulfill({ json: testRuntimeStatus() })
    if (path.endsWith('/events')) return route.fulfill({ json: [] })
    if (path === '/api/platform/environments' || path === `/api/platform/environments/${environment.id}`) {
      return route.fulfill({ json: path === '/api/platform/environments' ? [environment] : environment })
    }
    return route.fulfill({ status: 404, json: { code: 'not_found' } })
  })

  await page.setViewportSize({ width: 1280, height: 900 })
  await page.goto('/browser-tests/environment-install-harness.html?locale=en-US')
  await page.getByRole('button', { name: 'Edit configuration switch-geometry', exact: true }).click()
  const toggle = page.getByRole('dialog').getByRole('switch', { name: 'Enable jdtls', exact: true })

  for (const width of [1280, 390]) {
    await page.setViewportSize({ width, height: 900 })
    for (const checked of [false, true]) {
      await expect(toggle).toHaveAttribute('aria-checked', String(checked))
      await expect.poll(() => toggle.evaluate((element, checked) => {
        const box = element.getBoundingClientRect()
        const thumb = element.querySelector('.ui-switch-thumb')!.getBoundingClientRect()
        const style = getComputedStyle(element, '::before')
        const pixels = (value: string, size: number) => Number.parseFloat(value) * (value.endsWith('%') ? size / 100 : 1)
        const track = style.content === 'none' ? box : (() => {
          // Pseudo-elements have no DOMRect; resolve their positioned, translated rectangle.
          const translation = new DOMMatrixReadOnly(style.transform === 'none' ? undefined : style.transform)
          return new DOMRect(box.left + pixels(style.left, box.width) + translation.m41,
            box.top + pixels(style.top, box.height) + translation.m42, parseFloat(style.width), parseFloat(style.height))
        })()
        const centerOffset = thumb.top + thumb.height / 2 - track.top - track.height / 2
        const sideInset = checked ? track.right - thumb.right : thumb.left - track.left
        return {
          centered: Math.abs(centerOffset) <= 0.5,
          inset: Math.abs(sideInset - 3) <= 0.5,
          trackSize: [track.width, track.height],
          targetSize: [box.width, box.height],
        }
      }, checked)).toEqual({ centered: true, inset: true, trackSize: [40, 22], targetSize: width === 390 ? [44, 44] : [40, 22] })
      await toggle.click()
    }
  }
})
