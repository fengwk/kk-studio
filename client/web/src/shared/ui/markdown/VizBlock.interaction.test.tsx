import { fireEvent, render, screen, waitFor } from '@testing-library/react'
import { beforeEach, expect, it, vi } from 'vitest'
import { installVizThemeFixture } from '@/test-support/viz-theme-fixture'
import { VizBlock } from './VizBlock'

installVizThemeFixture()

beforeEach(() => {
  // 真实 KChart 会校验系列色对比度，使用应用背景色而非模拟渲染器的灰底。
  const style = document.createElement('style')
  style.textContent = ':root { --bg: #101412; --surface-raised: #202723; }'
  document.head.append(style)
  return () => style.remove()
})

it('positions a real KChart crosshair tooltip in screen coordinates and disposes it', async () => {
  const spec = {
    chart: 'line',
    data: [{ day: 'Mon', orders: 21 }, { day: 'Tue', orders: 32 }],
    encode: { category: 'day', value: 'orders' },
    interaction: ['crosshair'],
  }
  const view = render(<VizBlock syntax="kchart" code={JSON.stringify(spec)} />)
  await waitFor(() => expect(view.container.querySelector('svg[tabindex="0"]')).toBeInTheDocument())
  const svg = view.container.querySelector('svg[tabindex="0"]')!
  const plot = svg.querySelector('[data-kc-plot]')!
  const x = Number(svg.querySelector('circle[data-kc-label="Mon"]')!.getAttribute('cx'))
  const y = Number(plot.getAttribute('y'))
  // 只模拟本图的平移。未逆变换时指针会落在第二个点附近。
  Object.defineProperty(plot, 'getScreenCTM', { value: () => ({
    e: 500, f: 50, inverse: () => ({ e: -500, f: -50 }),
  }) })
  Object.defineProperty(svg, 'createSVGPoint', { value: () => ({
    x: 0, y: 0,
    matrixTransform({ e, f }: { e: number; f: number }) {
      return { x: this.x + e, y: this.y + f }
    },
  }) })
  const width = vi.spyOn(HTMLElement.prototype, 'offsetWidth', 'get').mockReturnValue(100)
  const height = vi.spyOn(HTMLElement.prototype, 'offsetHeight', 'get').mockReturnValue(60)
  try {
    fireEvent.pointerMove(svg, { clientX: x + 500, clientY: y + 60 })
    const tip = screen.getByRole('tooltip')
    expect(tip).toHaveTextContent('Mon')
    expect(tip).toHaveTextContent('21')
    expect(tip).toHaveStyle({ left: `${x + 512}px`, top: `${y + 54}px` })
  } finally {
    width.mockRestore()
    height.mockRestore()
    view.unmount()
  }
  expect(screen.queryByRole('tooltip')).toBeNull()
})
