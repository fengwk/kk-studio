import ReactMarkdown from 'react-markdown'
import { render, screen, waitFor } from '@testing-library/react'
import { beforeEach, describe, expect, it, vi } from 'vitest'
import { installVizThemeFixture } from '@/test-support/viz-theme-fixture'
import { MarkdownRenderer } from '@/shared/ui/markdown/MarkdownRenderer'

const kchart = vi.hoisted(() => ({
  diagram: vi.fn<(source: string, options: object) => Promise<{ svg: string | null; scene: object | null; diagnostics: [] }>>(),
  render: vi.fn<(spec: object, options: object) => Promise<{ svg: string | null; scene: object | null; table: null; diagnostics: [] }>>(),
  attach: vi.fn(),
  themes: { terminal: { style: {} } },
}))

vi.mock('@fengwk/kchart', () => kchart)

vi.mock('react-markdown', { spy: true })

installVizThemeFixture()

beforeEach(() => {
  vi.resetModules()
  kchart.diagram.mockReset()
  kchart.diagram.mockImplementation(async (source) => ({
    svg: `<svg data-source="${source}"></svg>`,
    scene: { width: 100, height: 100, children: [] },
    diagnostics: [],
  }))
})

describe('MarkdownRenderer', () => {
  it('renders GFM table, bold text and inline code', () => {
    render(
      <MarkdownRenderer
        content={[
          '**hello** `code`',
          '',
          '| a | b |',
          '| - | - |',
          '| 1 | 2 |',
        ].join('\n')}
      />,
    )
    expect(screen.getByText('hello').tagName).toBe('STRONG')
    expect(screen.getByText('code').tagName).toBe('CODE')
    expect(screen.getByRole('table')).toBeInTheDocument()
  })

  it('returns null for blank content', () => {
    const { container } = render(<MarkdownRenderer content="   " />)
    expect(container).toBeEmptyDOMElement()
  })

  it('returns null when content is empty', () => {
    const { container } = render(<MarkdownRenderer content="" />)
    expect(container).toBeEmptyDOMElement()
  })

  it('renders inline code without highlight classes or block shell', () => {
    const view = render(<MarkdownRenderer content="prefix `const x = 1` suffix" />)
    const code = screen.getByText('const x = 1')
    expect(code.tagName).toBe('CODE')
    expect(code.className).toContain('md-inline-code')
    expect(code.className).not.toContain('hljs')
    expect(view.container.querySelector('.md-code-shell')).toBeNull()
  })

  it('keeps a single unlabelled fenced line in a block with a copy button', () => {
    const { container } = render(<MarkdownRenderer content={'```\nhello\n```'} />)
    expect(container.querySelector('pre code')).toHaveTextContent('hello')
    expect(container.querySelector('.md-code-copy')).toBeInTheDocument()
  })

  it('renders TS fenced code as a highlighted block', () => {
    const view = render(
      <MarkdownRenderer
        content={[
          '```ts',
          'const value: number = 1',
          'const doubled = value * 2',
          '```',
        ].join('\n')}
      />,
    )
    const shell = view.container.querySelector('.md-code-shell')
    expect(shell).not.toBeNull()
    expect(shell?.querySelector('code.language-ts')).not.toBeNull()
    expect(shell?.querySelector('code.hljs')).not.toBeNull()
    expect(shell?.querySelectorAll('.hljs-keyword').length).toBeGreaterThan(0)
    expect(screen.getByRole('button', { name: '复制代码' })).toBeInTheDocument()
  })

  it('renders a closed mermaid fence through VizBlock', async () => {
    const view = render(
      <MarkdownRenderer
        content={['intro', '', '```mermaid', 'graph TD; A-->B', '```', '', 'outro'].join('\n')}
      />,
    )
    expect(screen.getByText('intro')).toBeInTheDocument()
    expect(screen.getByText('outro')).toBeInTheDocument()

    await waitFor(() => {
      expect(view.container.querySelector('.md-viz svg')?.getAttribute('data-source')).toBe('graph TD; A-->B')
    })
    expect(kchart.diagram).toHaveBeenCalledWith('graph TD; A-->B', expect.anything())
  })

  it('only parses the growing tail after a closed diagram', async () => {
    const prefix = 'stable **text**\n'
    const content = `${prefix}\`\`\`mermaid\ngraph TD; A-->Z\n\`\`\`\ntail`
    const parser = vi.mocked(ReactMarkdown).mockClear()
    const inputs = () => parser.mock.calls.map(([props]) => props.children)
    const view = render(<MarkdownRenderer content={content} />)
    await waitFor(() => expect(view.container.querySelector('.md-viz svg')).toBeInTheDocument())
    expect(inputs()).toEqual([prefix, '\ntail'])
    view.rerender(<MarkdownRenderer content={`${content} grows`} />)
    expect(inputs()).toEqual([prefix, '\ntail', '\ntail grows'])
    expect(screen.getByText('tail grows')).toBeInTheDocument()
  })

  it('shares reference definitions across a closed diagram without remounting it', async () => {
    const content = ['[guide][ref]', '', '```mermaid', 'graph TD; X-->Z', '```', '', '```', '[ref]: /fake', '```'].join('\n')
    const view = render(<MarkdownRenderer content={content} />)
    const diagram = await waitFor(() => {
      const svg = view.container.querySelector('.md-viz svg')
      expect(svg).toBeInTheDocument()
      return svg
    })
    expect(screen.queryByRole('link')).toBeNull()
    const withMath = [content, '', '$$', '', '[ref]: /fake', '', '$$'].join('\n')
    view.rerender(<MarkdownRenderer content={withMath} />)
    expect(view.container.querySelector('.katex-display')).toBeInTheDocument()
    expect(screen.queryByRole('link')).toBeNull()
    const defined = `${withMath}\n\n[REF]: /guide\n\n[local][ref]`
    view.rerender(<MarkdownRenderer content={defined} />)
    expect(screen.getByRole('link', { name: 'guide' })).toHaveAttribute('href', '/guide')
    expect(screen.getByRole('link', { name: 'local' })).toHaveAttribute('href', '/guide')
    expect(view.container.querySelector('.md-viz svg')).toBe(diagram)
    expect(kchart.diagram).toHaveBeenCalledTimes(1)

    // 定义从流式尾段变成两图之间的稳定段后，前后两个方向仍应可用。
    view.rerender(<MarkdownRenderer content={`${defined}\n\n\`\`\`mermaid\ngraph TD; X-->Y\n\`\`\`\n\n[last][ref]`} />)
    await waitFor(() => expect(view.container.querySelectorAll('.md-viz svg')).toHaveLength(2))
    expect(screen.getByRole('link', { name: 'guide' })).toHaveAttribute('href', '/guide')
    expect(screen.getByRole('link', { name: 'last' })).toHaveAttribute('href', '/guide')
    expect(view.container.querySelector('.md-viz svg')).toBe(diagram)
  })

  it('keeps an earlier quoted definition when a later segment defines the same label', async () => {
    const content = ['> [r]: /local', '', '[go][r]', '', '```mermaid', 'graph TD; L-->R', '```'].join('\n')
    const view = render(<MarkdownRenderer content={content} />)
    await waitFor(() => expect(view.container.querySelector('.md-viz svg')).toBeInTheDocument())
    expect(screen.getByRole('link', { name: 'go' })).toHaveAttribute('href', '/local')
    view.rerender(<MarkdownRenderer content={`${content}\n\n[r]: /later`} />)
    expect(screen.getByRole('link', { name: 'go' })).toHaveAttribute('href', '/local')
  })

  it('resolves earlier definitions without appending them inside an open code fence', async () => {
    const content = ['[r]: /first', '', '```mermaid', 'graph TD; P-->Q', '```', '', '[go][r]', '', '```', 'partial'].join('\n')
    const view = render(<MarkdownRenderer content={content} />)
    await waitFor(() => expect(view.container.querySelector('.md-viz svg')).toBeInTheDocument())
    expect(screen.getByRole('link', { name: 'go' })).toHaveAttribute('href', '/first')
    expect(view.container.querySelector('pre code')?.textContent).toBe('partial\n')
  })

  it('renders adjacent closed fences and skips blank md segments', async () => {
    // 相邻闭合 fence 之间只有空行：该 md 段被跳过，每段独立成图。
    // 用全新源码避免命中其他用例写入的模块级 svgCache。
    const view = render(
      <MarkdownRenderer
        content={[
          '```mermaid',
          'graph LR; A-->C',
          '```',
          '```mermaid',
          'sequenceDiagram; X-->Y',
          '```',
        ].join('\n')}
      />,
    )
    await waitFor(() => {
      expect(view.container.querySelectorAll('.md-viz')).toHaveLength(2)
    })
    await waitFor(() => {
      expect(view.container.querySelector('.md-viz svg')?.getAttribute('data-source')).toBe('graph LR; A-->C')
    })
    expect(kchart.diagram).toHaveBeenCalledTimes(2)
    expect(kchart.diagram).toHaveBeenCalledWith('graph LR; A-->C', expect.anything())
  })

  it('renders an unclosed mermaid fence as a plain code block', () => {
    const view = render(
      <MarkdownRenderer content={['```mermaid', 'graph TD; A-->B'].join('\n')} />,
    )
    const shell = view.container.querySelector('.md-code-shell')
    expect(shell).not.toBeNull()
    // mermaid 不是已注册的高亮语言：rehype-highlight 保留 hljs 前缀 class 但产出无高亮 token，也绝不走 VizBlock。
    expect(shell?.querySelector('code.language-mermaid')).not.toBeNull()
    expect(shell?.querySelector('.hljs-keyword')).toBeNull()
    expect(screen.getByRole('button', { name: '复制代码' })).toBeInTheDocument()
    expect(kchart.diagram).not.toHaveBeenCalled()
  })

  it('opens external links in a new tab with safe rel', () => {
    render(<MarkdownRenderer content="[docs](https://example.com/guide)" />)
    const link = screen.getByRole('link', { name: 'docs' })
    expect(link).toHaveAttribute('href', 'https://example.com/guide')
    expect(link).toHaveAttribute('target', '_blank')
    expect(link).toHaveAttribute('rel', 'noreferrer noopener')
  })

  it('renders KaTeX math', () => {
    const view = render(
      <MarkdownRenderer
        content={['inline $a^2+b^2=c^2$', '', '$$', 'E=mc^2', '$$'].join('\n')}
      />,
    )
    // 生产配置 output:'html'，KaTeX 只产出 katex-html 渲染树。
    expect(view.container.querySelectorAll('.katex')).toHaveLength(2)
    expect(view.container.querySelector('.katex-html')?.textContent).toContain('a')
    expect(view.container.querySelector('.katex-display')).not.toBeNull()
    expect(
      view.container.querySelector('.katex-display .katex-html')?.textContent,
    ).toContain('E')
  })

  it('applies tone and className to the root', () => {
    const view = render(
      <MarkdownRenderer content="text" tone="muted" className="custom-md" />,
    )
    const root = view.container.querySelector('.md-root')
    expect(root).not.toBeNull()
    expect(root?.classList.contains('md-tone-muted')).toBe(true)
    expect(root?.classList.contains('custom-md')).toBe(true)
  })

  it('falls back to the source view when the diagram is invalid', async () => {
    kchart.diagram.mockResolvedValueOnce({ svg: null, scene: null, diagnostics: [] })
    const view = render(<MarkdownRenderer content={'```mermaid\nnot a graph\n```'} />)

    await waitFor(() => {
      expect(view.container.querySelector('code.language-mermaid')).toHaveTextContent('not a graph')
    })
    expect(screen.queryByRole('img', { name: '图表' })).not.toBeInTheDocument()
  })
})

/**
 * preserveRawText：只把 raw 节点转成安全 span.md-raw-text（保留原始换行），
 * 不解析/执行 HTML，也不改变普通 Markdown 文本与块间分隔的渲染。
 */
describe('MarkdownRenderer preserveRawText', () => {
  const RAW_BLOCK = '<read-files>\nsrc/a.ts\nsrc/b.ts\n</read-files>'

  it('keeps raw HTML as escaped text without a raw span by default', () => {
    const view = render(<MarkdownRenderer content={RAW_BLOCK} />)
    expect(view.container.querySelector('.md-raw-text')).toBeNull()
    expect(view.container.textContent).toContain('<read-files>')
    expect(view.container.querySelector('read-files')).toBeNull()
  })

  it('renders a root raw block as one safe pre-wrap span preserving newlines', () => {
    const view = render(<MarkdownRenderer content={RAW_BLOCK} preserveRawText />)
    const spans = view.container.querySelectorAll('.md-raw-text')
    expect(spans).toHaveLength(1)
    expect(spans[0].tagName).toBe('SPAN')
    // 子节点是原始字符串，标签、内容与换行都不丢失。
    expect(spans[0].textContent).toBe(RAW_BLOCK)
    expect(view.container.querySelector('read-files')).toBeNull()
    expect(view.container.querySelector('script')).toBeNull()
  })

  it('keeps normal Markdown while rendering adjacent raw XML blocks separately', () => {
    const view = render(
      <MarkdownRenderer
        preserveRawText
        content={[
          '# 摘要',
          '',
          '- 一项',
          '',
          '```ts',
          'const ok = true',
          '```',
          '',
          RAW_BLOCK,
          '',
          '<modified-files>\nsrc/c.ts\n</modified-files>',
        ].join('\n')}
      />,
    )
    expect(view.container.querySelector('.md-root h1')?.textContent).toBe('摘要')
    expect(view.container.querySelectorAll('.md-root li')).toHaveLength(1)
    expect(view.container.querySelector('.md-code-block')?.textContent).toContain('const ok = true')

    const spans = view.container.querySelectorAll('.md-raw-text')
    expect(spans).toHaveLength(2)
    expect(spans[0].textContent).toBe(RAW_BLOCK)
    expect(spans[1].textContent).toBe('<modified-files>\nsrc/c.ts\n</modified-files>')
    // 块间换行分隔节点保持普通 text，不被当成 raw。
    expect(view.container.textContent).not.toContain('md-raw-text')
  })

  it('keeps an inline unknown tag inside the paragraph instead of parsing it', () => {
    const view = render(
      <MarkdownRenderer preserveRawText content={'before <custom-tag data-x="1">x</custom-tag> after'} />,
    )
    const paragraph = view.container.querySelector('p')
    expect(paragraph).not.toBeNull()
    const span = paragraph?.querySelector('.md-raw-text')
    expect(span?.textContent).toBe('<custom-tag data-x="1">')
    expect(view.container.querySelector('custom-tag')).toBeNull()
  })

  it('never executes raw script or image HTML', () => {
    const view = render(
      <MarkdownRenderer
        preserveRawText
        content={'<script>window.__raw = true</script>\n\n<img src="https://example.invalid/x.png" onerror="window.__raw = true" />'}
      />,
    )
    expect(view.container.querySelector('script')).toBeNull()
    expect(view.container.querySelector('img')).toBeNull()
    expect(view.container.textContent).toContain('<script>')
  })

  it('isolates preserveRawText between rerenders of the same content', () => {
    const view = render(<MarkdownRenderer content={RAW_BLOCK} preserveRawText />)
    expect(view.container.querySelector('.md-raw-text')).not.toBeNull()

    view.rerender(<MarkdownRenderer content={RAW_BLOCK} />)
    expect(view.container.querySelector('.md-raw-text')).toBeNull()
    expect(view.container.textContent).toContain('<read-files>')
  })
})
